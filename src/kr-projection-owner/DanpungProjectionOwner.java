package com.ev6.cpwl;

import android.app.Activity;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.dipo.DiPOManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.ServiceManager;
import android.phoneprojection.IPPActionListener;
import android.phoneprojection.IPPManager;
import android.phoneprojection.WLDeviceInfo;
import android.util.Log;
import com.daudio.app.dipo.telechips.CarPlayReturn;
import com.daudio.app.dipo.telechips.CarPlayService;
import com.hkmc.Feature;
import com.hkmc.userprofile.UserProfileManager;
import java.util.HashMap;
import kr.danpung.usbexisting.WirelessPolicy;

public final class DanpungProjectionOwner extends IPPActionListener.Stub {
    static final String TAG="DanpungPPOwner";
     
    static final long EXPLICIT_WATCHDOG_MS=10000L;
     
    static final long EXPLICIT_NATIVE_WAIT_MS=5000L;
     
    static final long CANCEL_TARGET_MS=40000L;
     
    static final long DETACH_WAIT_MS=1000L;
     
    static final String BRIDGE_GATE_KEY="persist.danpung.owner.r4bridge";
     
    static final long DETAILS_RETRIES=6L;
     
    static final long ATTACH_YOUNG_NS=15000000000L;
     
    static final long BT_ATTACH_PENDING_NS=5000000000L;
    /** A BT attach may look again this often, for at most this long, while the theme reply is about to be published. */
    static final long ATTACH_HOLD_STEP_MS=100L, ATTACH_HOLD_NS=1000000000L;
    static volatile boolean btAttachPending;
    static volatile long btAttachPendingAt;
    static volatile DanpungProjectionOwner current;
    static final Actions actions=new Actions();
    static final int BIND_NONE=0;
    static final int BIND_IN_FLIGHT=1;
    static final int BIND_CONFIRMED=2;
    static final int BIND_UNKNOWN=3;
    static final int ATTEMPT_VERIFYING=1;
    static final int ATTEMPT_APPROVED=2;
    static final int ATTEMPT_DEFERRED=3;
    static final int ATTEMPT_REVOKED=4;
    static final long EARLY_SPP_BUFFER_NS=5000000000L;
    static final long RETIRED_DUP_WINDOW_NS=3000000000L;
    static final long RETIRING_UNSTARTED_TTL_NS=15000000000L;
    static final long RETIRING_STARTED_TTL_NS=20000000000L;
    static final long END_RETRY_MS=250L;
    static final long END_MAX_TRIES=4L;
    static final int MAX_RETIRING=4;
    static final int MAX_OWED_ENDS=4;
    static final int OP_END_RETRY=19;
    static final int OP_RECHECK_FINALIZE=20;
    static final int OP_THEME_BOOTSTRAP_FAIL=21;
    static final int OP_THEME_GUARD_TRIPPED=22;
    static final int OP_RETURN_SPP=23;
    static final long THEME_FAIL_DETACH_MIN_AGE_NS=2000000000L;
    static final int DIPO_CONN_UNKNOWN=-1;
    static final int DIPO_CONN_DISCONNECTED=0;
    static final int DIPO_CONN_IAP2_CONNECTED=1;
    static final int DIPO_CONN_INITIALIZED=2;
    static final int DIPO_CONN_STARTED=3;
    static final int DIPO_CONN_ACTIVATED=4;
    static final int DIPO_CONN_FINALIZED=5;
    static final long AMBIGUOUS_RECHECK_DELAY_MS=250L;
    static final long AMBIGUOUS_RECHECK_MAX_TRIES=3L;
    /** Host test seam (-1 uses System.nanoTime()). */
    static volatile long testMonoNs=-1L;
    final CarPlayService service;
    // A successful remote NEXT can precede the asynchronous phone title. Keep only one
    // candidate in this service/session; an unrelated consumer command supersedes it.
    private HudNext hudNext;
    static final long HUD_NEXT_NS = 2000000000L;
    private static final class HudNext {
        final Object dipo;
        final String previousTitle;
        int requestedKey = -1;
        final long generation, at;
        Thread dispatch, pressWorker, releaseWorker;
        boolean down, up;
        HudNext(Object dipo, String previousTitle, long generation, long at) {
            this.dipo = dipo;
            this.previousTitle = previousTitle;
            this.generation = generation;
            this.at = at;
            this.dispatch = Thread.currentThread();
        }
    }
    final Handler worker;
    final BondReceiver bonds;
    final UserProfileManager profile;
    volatile IPPManager manager;
    volatile long managerBindGen=-1L;
    boolean receiverRegistered;
    // Written under the owner monitor. Delayed UI/audio work must be able to check
    // the generation without taking that monitor while holding AutoCarPlay.class.
    volatile long generation;
    final Object autoOwnerId=new Object();
    long selectedAutoGeneration=-1L;
    long createdAtNs;
    boolean createdSeen, nativeStarted, nativeFinalized, nativeWired, connectedPosted, endPosted;
    boolean readyPosted, status3Attempted, status3Confirmed;
    long confirmedBindGen=-1L;
    boolean closing, disconnectRequested;
    String handshake, pendingHandshake;
    Object queueToken=new Object();
    // The queue token of the one BT attach that is postponed for the theme.
    private Object heldAttach;
    // Only an involuntary end of a confirmed wireless session can arm this.
    // The next bootstrap/selection replaces queueToken even before created().
    private Object returnToken;
    private boolean returnCheckPosted;
    private int wirelessCycle=-1;
    Peer active, explicitConnect, connectRequest;
    long attemptSeq;
    Attempt pendingAttempt, activeAttempt, deferredAttempt;
    int sessionOriginUser=-1;
    int pendingOriginUser=-1;
    boolean failedFinalizeOwed;
    long wiredGen=-1L;
    long retiredDuringGen=-1L;
    long retiredDuringAtNs;
    long ambiguousFinalizeGen=-1L;
    long ambiguousRecheckTries;
    boolean ambiguousRecheckArmed;
    long pendingAmbiguousFinalizeGen=-1L;
    long unattributedStatusEndGen=-1L;
    boolean activeEndAttributed;
    final java.util.ArrayList<SessionSlot> retiring=new java.util.ArrayList<SessionSlot>();
    final java.util.ArrayList<OwedEnd> owedEnds=new java.util.ArrayList<OwedEnd>();
    boolean endRetryScheduled;
    long currentEndTries;
    boolean currentEndRetryArmed;
     
    Peer pendingEnd;
    boolean pendingEndSuperseded;
     
    Peer endSubmitting;
     
    Peer cancelTarget;
     
    Peer fallback;
     
    Held held;
     
    long finals;
     
    long attachAt;
     
    long explicitSpent;
     
    boolean attachCreated, attachEnded, detachSent;
    Peer blockedEnded;
    /** Worker thread only: the last silent publish line, so a repeat of it stays quiet. */
    long quietToken=-1L;
    String quietText;
     
    static final long STOP_RETRY_MS=500L;
     
    static final long STOP_REREGISTER_MS=1000L;
    static final long STOP_LAST_RETRY_MS=2000L;
    static final long STOP_DEADLINE_MS=3000L;
    static final long STOP_TRIES=3L;
     
    /** Who asked for a native end, as written in cpstop v=2. A session that ends without a cpstop row was ended by the
     * phone, the link or stock. Theme recovery and leftover attaches detach Bluetooth only and keep their own events. */
    static final int WHY_REQUESTED=1, WHY_UNPAIRED=2, WHY_REFUSED_SESSION=3, WHY_CANCELLED_LATE=4, WHY_BLOCKED_RETURNED=5,
            WHY_AA_AT_DETAILS=6, WHY_AA_AT_START=7, WHY_WIRED_SWITCH=8;
    static final int RET_NOT_INITIALIZED=17;
    static final int STOP_DIPO_MSG=0x1c;
    Peer stopPeer;
    long stopGen, stopTry, stopAt;
    // Kept after the retries end: their last line is written outside the monitor.
    int stopWhy;
    boolean stopArmed, stopReregistered, stopFallbackSent;
    /** CarPlay controller ids from native onControllerAdded/Removed. Memory only, never logged. */
    final HashMap<String,Boolean> controllers=new HashMap<String,Boolean>();
    boolean ctlSeen;
    long ctlEvent, ctlAt, startedAt=-1L;
    static long stopSequence;
    final HashMap<String,Peer> known=new HashMap<String,Peer>();
    final HashMap<String,Boolean> blocked=new HashMap<String,Boolean>();
    final HashMap<String,Boolean> deleted=new HashMap<String,Boolean>();

    static final class BinderDeath implements IBinder.DeathRecipient {
        final IBinder binder;
        final long gen;
        BinderDeath(IBinder binder,long gen) { this.binder=binder;this.gen=gen; }
        @Override public void binderDied() { actions.onBinderDied(binder,gen); }
    }
    static final class Attempt {
        final long id;
        final Peer peer;
        final long createdNs;
        int state;
        boolean earlySppSeen;
        long earlySppNs;
        Attempt(long id,Peer peer,long createdNs,int state) {
            this.id=id;this.peer=peer;this.createdNs=createdNs;this.state=state;
        }
    }
    static final class SessionSlot {
        final long generation;
        final int transport;
        final Peer peer;
        final boolean started;
        final boolean connectedPosted;
        final boolean status3Attempted;
        final boolean endPosted;
        final boolean disconnectRequested;
        final boolean attachCreated;
        final long retiredAtNs;
        SessionSlot(long generation,int transport,Peer peer,boolean started,
                boolean connectedPosted,boolean status3Attempted,boolean endPosted,
                boolean disconnectRequested,boolean attachCreated,long retiredAtNs) {
            this.generation=generation;this.transport=transport;this.peer=peer;this.started=started;
            this.connectedPosted=connectedPosted;this.status3Attempted=status3Attempted;this.endPosted=endPosted;
            this.disconnectRequested=disconnectRequested;this.attachCreated=attachCreated;this.retiredAtNs=retiredAtNs;
        }
    }
    static final class OwedEnd {
        final Peer peer;
        boolean superseded;
        final boolean uncertainStart;
        long tries;
        boolean submitting;
        OwedEnd(Peer peer,boolean superseded,boolean uncertainStart,long tries) {
            this.peer=peer;this.superseded=superseded;this.uncertainStart=uncertainStart;this.tries=tries;
        }
    }

    static final class Peer {
        final String address, deviceId, mac, name;
        final int user;
        final long generation;
        final boolean learned;
        Peer(String address,String deviceId,String mac,String name,int user,long generation) {
            this(address,deviceId,mac,name,user,generation,true);
        }
        Peer(String address,String deviceId,String mac,String name,int user,long generation,boolean learned) {
            this.address=address;this.deviceId=deviceId;this.mac=mac;this.name=name;
            this.user=user;this.generation=generation;this.learned=learned;
        }
        String key() { return user+":"+address; }
    }
    /** Native calls onSessionDetails once, on its own thread, so it can land before created. */
    static final class Held {
        final String deviceId, mac, model;
        final byte[] bytes;
        final long finals; // the finalize count when native delivered this
        long tries; // long: add-int/2addr is not an opcode the API 19 Dalvik verifier / chain DEX analyzer models
        Held(String deviceId,String mac,String model,byte[] bytes,long finals) {
            this.deviceId=deviceId;this.mac=mac;this.model=model;this.bytes=bytes;this.finals=finals;
        }
    }
    DanpungProjectionOwner(CarPlayService cp) {
        service=cp;worker=Bridge.handler();bonds=new BondReceiver(this);
        profile=Feature.hasFeature("com.hkmc.software.user.profile")?new UserProfileManager(cp):null;
    }
     
    static boolean logOn() {
        try {
            java.lang.reflect.Method get=Class.forName("android.os.SystemProperties").getMethod("get",String.class);
            Object value=get.invoke(null,"persist.danpung.log");
            if(value==null||"".equals(value))value=get.invoke(null,"persist.danpung.lane.log");
            // if/return rather than "return !x": no xor-int, which the API 19 Dalvik verifier / chain DEX analyzer does not model
            if("1".equals(value))return true;
            return false;
        } catch(Throwable error) { return false; }
    }
    static void log(String message) { if(logOn())Log.i(TAG,message); }
    static String sysProp(String key) {
        try {
            Object value=Class.forName("android.os.SystemProperties").getMethod("get",String.class).invoke(null,key);
            return value==null?"":String.valueOf(value);
        } catch(Throwable error) { return ""; }
    }
     
    static final String PROP_CP_STOPPING="sys.danpung.cp.stopping";
    public static void cpStoppingSet(boolean stopping) {
        try {
            Class.forName("android.os.SystemProperties").getMethod("set",String.class,String.class)
                    .invoke(null,PROP_CP_STOPPING,stopping?"1":"0");
        } catch(Throwable error) { }
    }
     
    public static boolean skipWirelessUsbReset() {
        try {
            if(Bridge.sUsb)return false;
            boolean ownerWireless=false;
            DanpungProjectionOwner o=current;
            if(o!=null) {
                synchronized(o) {
                    if(!o.closing&&!o.nativeWired&&(o.active!=null||o.explicitConnect!=null||o.nativeStarted))ownerWireless=true;
                }
            }
            if(Bridge.sSession||Bridge.sCpClient||Bridge.sCpWireless||ownerWireless) {
                log("cp skip wireless resetUSB");
                return true;
            }
        } catch(Throwable error) { }
        return false;
    }
     
    /** Build-only policy. Disabled builds omit the OEM g(Z)Z edit, all
     * timestamp updates and this class from the installed DEX. */
    public static final class BtRetention {
        static final boolean RETAIN_BT = false;
        private static final long TAIL_NS = 5000000000L;
        static volatile long wirelessEndNs = -1L;

        private BtRetention() {}

        static boolean eligible(boolean wireless, boolean usb, long end, long now) {
            return wireless || (!usb && end >= 0 && now >= end && now - end <= TAIL_NS);
        }

        public static boolean keep() {
            return RETAIN_BT && eligible(Bridge.sCpWireless, Bridge.sUsb, wirelessEndNs, System.nanoTime());
        }
    }

    static volatile Object runtimeProbe=Object.class;
    /** Host/DEX test seam (-1 reads live GPM binder status; >=0 overrides getGpmStatus()). */
    static volatile int aaStatusOverride=-1;
    static volatile IBinder gpmBinder;
    static volatile java.lang.reflect.Method gpmAsInterface, gpmGetStatus;
    long aaSuppressedGen=-1L;
    /** Memory-only normalized address of the last peer whose auto/unsolicited CarPlay attach was skipped during AA. */
    String lastBlockedPeer;
    /** A phone the user paired just now (BOND_BONDING -> BOND_BONDED) may take over a live wireless AA for 90 s. */
    static final long FRESH_BOND_NS=90000000000L;
    static final String FRESH_BOND_AA_LINE="cp fresh bond attach allowed during aa";
    /** One-shot approval {address, user, time}: cleared by expiry, stop, BOND_NONE, another phone's explicit tap or
     * its connected post. Plain fields, so the DiPO DEX gains no class. */
    String freshBondAddr;
    int freshBondUser=-1;
    long freshBondAtNs;
    void clearFreshBondLocked() { freshBondAddr=null;freshBondUser=-1;freshBondAtNs=0L; }
    /** R2 P1-1A: the last SPP bootstrap allowAuto refused, and when. Its own BONDING -> BONDED within this window
     * re-enters that bootstrap once (the BTCM connect can beat the bond broadcast, and nothing else retries it). */
    static final long REFUSED_REBOOTSTRAP_NS=10000000000L;
    String refusedAutoAddr;
    long refusedAutoAtNs;
    void noteAutoRefusedLocked(String normalized) { refusedAutoAddr=normalized;refusedAutoAtNs=monoNs(); }
    void consumeFreshBondLocked(Peer peer) {
        if(freshBondAddr!=null&&peer!=null&&same(freshBondAddr,peer.address))clearFreshBondLocked();
    }
    boolean freshBondApprovedLocked(String normalized,int user) {
        if(freshBondAddr==null||closing)return false;
        long age=monoNs()-freshBondAtNs;
        if(age<0L||age>FRESH_BOND_NS) { clearFreshBondLocked();return false; }
        return user>=0&&freshBondUser==user&&same(normalized,freshBondAddr);
    }
    /** The fresh bond names the peer this generation's native session belongs to (attributed, else handshake). */
    boolean freshBondSessionLocked() {
        if(freshBondAddr==null)return false;
        if(active!=null)return freshBondApprovedLocked(active.address,active.user);
        String addr=present(handshake)?handshake:pendingHandshake;
        return present(addr)&&freshBondApprovedLocked(normal(addr),freshBondUser);
    }
    /** True when Android Auto projection is running (IGpmInterfaces.getGpmStatus() >= 6). Never called under monitor. */
    static boolean isAaProjectionActive() {
        int ov=aaStatusOverride;
        if(ov>=0) {
            if(ov>=6)return true;
            return false;
        }
        Object probe=runtimeProbe;
        if(!(probe instanceof Class))return false;
        try {
            java.lang.reflect.Method asIntf=gpmAsInterface;
            java.lang.reflect.Method getSt=gpmGetStatus;
            if(asIntf==null||getSt==null) {
                Class<?> stub=Class.forName("com.hkmc.gpm.IGpmInterfaces$Stub");
                asIntf=stub.getMethod("asInterface",IBinder.class);
                Class<?> intf=Class.forName("com.hkmc.gpm.IGpmInterfaces");
                getSt=intf.getMethod("getGpmStatus");
                gpmAsInterface=asIntf;
                gpmGetStatus=getSt;
            }
            IBinder b=gpmBinder;
            if(b==null||!b.isBinderAlive()) {
                b=ServiceManager.getService("gpm");
                gpmBinder=b;
            }
            if(b==null)return false;
            Object svc=asIntf.invoke(null,b);
            if(svc==null)return false;
            Object st=getSt.invoke(svc);
            if(st instanceof Integer&&((Integer)st).intValue()>=6)return true;
            return false;
        } catch(Throwable error) {
            gpmBinder=null;
            return false;
        }
    }
    boolean sessionActiveLocked() {
        if(Bridge.sUsb||nativeWired)return true;
        if(active!=null&&nativeStarted&&!nativeFinalized)return true;
        return false;
    }
    boolean explicitApprovedForLocked(String normalized,int user) {
        if(explicitConnect!=null&&explicitConnect.user==user&&same(normalized,explicitConnect.address))return true;
        return false;
    }
    static long monoNs() {
        long ov=testMonoNs;
        if(ov>=0L)return ov;
        return System.nanoTime();
    }
    private boolean hudSessionLocked() {
        return current == this && nativeStarted && !nativeFinalized && nativeWired == Bridge.sUsb
                && !closing && !disconnectRequested;
    }
    public static boolean hudPlaybackActive() {
        DanpungProjectionOwner owner = current;
        if (owner == null) return false;
        synchronized (owner) { return owner.hudSessionLocked(); }
    }
    private HudNext hudNextLocked() {
        HudNext next = hudNext;
        if (next != null) {
            long age = monoNs() - next.at;
            if (!hudSessionLocked() || generation != next.generation || age < 0 || age > HUD_NEXT_NS) hudNext = null;
        }
        return hudNext;
    }
    /** Called only by the navigation-equipped HUD's explicit remote single-NEXT branch. */
    public static void hudNextBegin(Object dipo, String previousTitle) {
        hudRemoteBegin(dipo, previousTitle, -1);
    }
    public static void hudRemoteBegin(Object dipo, String previousTitle, int requestedKey) {
        DanpungProjectionOwner o = current;
        if (o == null) return;
        synchronized (o) {
            HudNext prev = o.hudNextLocked();
            String base = previousTitle;
            if ((base == null || base.length() == 0) && prev != null && prev.dipo == dipo
                    && prev.previousTitle != null && prev.previousTitle.length() != 0) {
                base = prev.previousTitle;
            }
            o.hudNext = o.hudSessionLocked() && dipo != null
                    && base != null && base.length() != 0
                    ? new HudNext(dipo, base, o.generation, monoNs()) : null;
            if (o.hudNext != null) o.hudNext.requestedKey = requestedKey;
        }
    }
    /** V039 starts an independent thread for each half. Bind its identity before Thread.start(). */
    public static void hudConsumerWorker(Thread worker, CarPlayService cp, int key, boolean down, int nextKey) {
        DanpungProjectionOwner o = current;
        if (o == null || cp != o.service) return;
        synchronized (o) {
            HudNext next = o.hudNextLocked();
            if (next == null) return;
            if (key != (next.requestedKey < 0 ? nextKey : next.requestedKey) || next.dispatch != Thread.currentThread() || worker == null
                    || (down ? next.pressWorker != null : next.pressWorker == null || next.releaseWorker != null)) {
                o.hudNext = null;
            } else if (down) {
                next.pressWorker = worker;
            } else {
                next.releaseWorker = worker;
            }
        }
    }
    /** JNI return from the bound worker. onConsumer() itself only acknowledges thread creation. */
    public static void hudConsumerResult(Thread worker, int result) {
        DanpungProjectionOwner o = current;
        if (o == null) return;
        synchronized (o) {
            HudNext next = o.hudNextLocked();
            if (next == null || worker == null || (worker != next.pressWorker && worker != next.releaseWorker)) return;
            if (result != 0) o.hudNext = null;
            else if (worker == next.pressWorker) next.down = true;
            else next.up = true;
        }
    }
    public static void hudNextEnd(Object dipo, boolean completed) {
        DanpungProjectionOwner o = current;
        if (o == null) return;
        synchronized (o) {
            HudNext next = o.hudNextLocked();
            if (next == null || next.dipo != dipo || next.dispatch != Thread.currentThread()) return;
            if (completed && next.pressWorker != null && next.releaseWorker != null) next.dispatch = null;
            else o.hudNext = null;
        }
    }
    /** OEM has already validated display type and normalized a null title to the empty string. */
    public static boolean hudPhoneTitle(Object dipo, String title, int source) {
        DanpungProjectionOwner o = current;
        if (o == null) return false;
        synchronized (o) {
            if (source == 2 && title != null && title.length() != 0 && o.hudSessionLocked())
                o.nowTitleGen = o.generation;
            HudNext next = o.hudNextLocked();
            if (next == null || next.dipo != dipo || source != 2) return false;
            // Transient empty title during iOS track teardown must not consume the manual-skip marker.
            if (title == null || title.length() == 0) return false;
            o.hudNext = null;
            // The first non-empty PHONE title closes the request even when two tracks share the same title.
            return next.up && next.down && !title.equals(next.previousTitle);
        }
    }
    boolean bufferEarlySppLocked(String normalized,int user) {
        if(current!=this||closing||user<0||deleted.containsKey(normalized))return false;
        if(pendingAttempt!=null&&pendingAttempt.state==ATTEMPT_VERIFYING
                &&pendingAttempt.peer.user==user&&same(normalized,pendingAttempt.peer.address)) {
            pendingAttempt.earlySppSeen=true;
            pendingAttempt.earlySppNs=monoNs();
            return true;
        }
        return false;
    }
    boolean explicitPendingForLocked(String normalized) {
        if(explicitConnect!=null&&same(normalized,explicitConnect.address))return true;
        return false;
    }
    static boolean present(String text) { return text!=null&&text.length()!=0; }
     
    static boolean bridgeGateOff() {
        return false;
    }
    static boolean same(String a,String b) { return present(a)&&present(b)&&a.equalsIgnoreCase(b); }
    static String normal(String value) { return value==null?"":value.toUpperCase(java.util.Locale.US); }
    static DanpungProjectionOwner owner(CarPlayService cp) {
        DanpungProjectionOwner value=current;
        return value!=null&&value.service==cp?value:null;
    }
     
    static void climateAttach(CarPlayService cp) {
        try { new java.io.File(cp.getFilesDir(),"danpung-cpc.ready").delete(); } catch(Throwable error) { log("climate marker not cleared"); }
        try {
            new java.io.File(cp.getFilesDir(),"danpung-theme.ready").delete();
            new java.io.File(cp.getFilesDir(),"danpung-theme.reply").delete();
        } catch(Throwable error) { log("theme marker not cleared"); }
        try { kr.danpung.cpc.DanpungClimate.publishScreenWidth(cp); } catch(Throwable error) { log("screen width unavailable"); }
        try { kr.danpung.cpc.DanpungClimate.attach(cp); } catch(Throwable error) { log("climate unavailable"); }
        try { kr.danpung.cpc.DanpungTheme.attach(cp); } catch(Throwable error) { log("theme unavailable"); }
    }
    /** Called by service onCreate, after its original super call. */
    public static void attach(CarPlayService cp) {
        if(cp!=null)climateAttach(cp);
        try {
            if(cp==null)return;
            DanpungProjectionOwner value=current;
            if(value==null||value.service!=cp) {
                if(value!=null)value.stop();
                clearInitialNightMode();
                value=new DanpungProjectionOwner(cp);
                value.screenChannel=ScreenChannel.create(cp);
                try {
                    PanelLifecycle listener=new PanelLifecycle();
                    cp.getApplication().registerActivityLifecycleCallbacks(listener);
                    value.panelLifecycle=listener;
                } catch(Throwable unavailable) { log("panel lifecycle unavailable"); }
                current=value;
            }
            value.post(4,null);
        } catch(Exception error) { log("attach unavailable"); }
    }
     
    static void clearBtAttachPending() {
        btAttachPending=false;
    }
     
    public static void onSppUpAttached() {
        btAttachPendingAt=System.nanoTime();
        btAttachPending=true;
        try { WirelessPolicy.trace(12,0L,1); } catch(Throwable ignored) { }
    }
     
    public static boolean onSppDownDetach(String addr) {
        if(addr==null)return false;
        DanpungProjectionOwner value=current;
        boolean finalizeNow=false,stopped=false,detach=false;
        int ownerDisconnect=0;
        Peer promoted=null;
        ThemeNegEnd themeEnd=null;
        if(value!=null) {
            synchronized(value) {
                if(value.pendingAttempt!=null&&same(addr,value.pendingAttempt.peer.address))value.pendingAttempt.earlySppSeen=false;
                if(value.activeAttempt!=null&&same(addr,value.activeAttempt.peer.address))value.activeAttempt.earlySppSeen=false;
                if(!value.closing&&!value.nativeWired&&!value.nativeFinalized) {
                    boolean matchLive=false;
                    if(value.active!=null&&same(addr,value.active.address))matchLive=true;
                    else if(value.explicitConnect!=null&&same(addr,value.explicitConnect.address))matchLive=true;
                    if(matchLive) {
                        value.activeEndAttributed=true;
                        value.unattributedStatusEndGen=-1L;
                        if(value.pendingAmbiguousFinalizeGen==value.generation||value.ambiguousFinalizeGen==value.generation) {
                            boolean activeExplicitStop=value.disconnectRequested||value.stopPeer!=null||value.cancelTarget!=null;
                            ownerDisconnect=activeExplicitStop?1:0;
                            if(ownerDisconnect==1)detach=value.takeExplicitDetachLocked();
                            if(value.stopPeer!=null)stopped=true;
                            promoted=value.finishActiveWirelessLocked(true);
                            value.failedFinalizeOwed=false;
                            themeEnd=value.snapshotThemeNegEndLocked();
                            finalizeNow=true;
                        }
                    }
                }
            }
        }
        if(finalizeNow) {
            notifyThemeClimateAllEnded(1,ownerDisconnect,value.service,themeEnd,false);
            if(stopped) {
                value.stopLine(5,-1);
                synchronized(value) { value.stopClearLocked(); }
            }
            if(detach)value.post(17,null);
            value.post(0,null);
            if(promoted!=null&&!value.postFor(promoted.generation,1,promoted))value.revokePendingByPeer(promoted);
        }
        String sAddr=Bridge.sAddr;
        boolean match=same(addr,sAddr);
        if(match||(sAddr==null&&!Bridge.sSession))clearBtAttachPending();
        if(!Bridge.sSession&&!Bridge.sCpWireless&&!Bridge.sCpClient&&!Bridge.sUsb) {
            if(match||sAddr==null)return true;
        }
        return false;
    }
     
    public static boolean keepSessionOnComp4Disconnect() {
        if(!btAttachPending)return false;
        if(Bridge.sAddr==null||Bridge.sUsb||Bridge.sCpClient||Bridge.sCpWireless) {
            btAttachPending=false;
            return false;
        }
        long age=System.nanoTime()-btAttachPendingAt;
        if(age>=0L&&age<BT_ATTACH_PENDING_NS) {
            log("cp ignored stale comp4 disconnect during pending bt attach");
            return true;
        }
        btAttachPending=false;
        return false;
    }
     
    public static void onIap2Connected(int comp) {
        if(comp==1||comp==4||comp==5)clearBtAttachPending();
        if(comp!=4)return;
        try {
            String addr=Bridge.sAddr;
            com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager btcm=Bridge.sBtcm;
            if(addr!=null&&!Bridge.sUsb&&!Bridge.sCpClient&&!Bridge.sCpWireless&&btcm!=null&&btcm.IbtcmIsSppConnectedDevice(addr)) {
                if(!Bridge.sSession) {
                    Bridge.sSession=true;
                    log("cp restored sSession on iap2 comp4 connected");
                }
            }
        } catch(Throwable error) { }
    }
    void enqueueSlotOwedEndLocked(SessionSlot slot) {
        if(slot.transport==1&&slot.peer!=null&&(slot.connectedPosted||slot.status3Attempted)&&!slot.endPosted) {
            boolean uncertain=false;
            if(!slot.connectedPosted&&slot.status3Attempted)uncertain=true;
            enqueueOwedEndLocked(new OwedEnd(slot.peer,true,uncertain,0L));
        }
    }
    void pruneExpiredRetiringLocked(long nowNs) {
        for(int i=retiring.size()-1;i>=0;i--) {
            SessionSlot s=retiring.get(i);
            long age=nowNs-s.retiredAtNs;
            long ttl=s.started?RETIRING_STARTED_TTL_NS:RETIRING_UNSTARTED_TTL_NS;
            if(age<0L||age>ttl) {
                retiring.remove(i);
                enqueueSlotOwedEndLocked(s);
            }
        }
    }
    void pushRetiringLocked(SessionSlot slot) {
        if(slot==null)return;
        pruneExpiredRetiringLocked(slot.retiredAtNs);
        while(retiring.size()>=MAX_RETIRING)retiring.remove(0);
        retiring.add(slot);
    }
    boolean shouldRetirePreviousLocked(long nowNs) {
        if(nativeFinalized)return false;
        if(!createdSeen&&!nativeStarted&&!nativeWired)return false;
        if(!nativeStarted&&!connectedPosted&&!status3Attempted&&createdAtNs>0L) {
            long age=nowNs-createdAtNs;
            if(age<0L||age>RETIRING_UNSTARTED_TTL_NS)return false;
        }
        return true;
    }
    void retirePreviousLocked(long nowNs) {
        if(nativeWired) {
            pushRetiringLocked(new SessionSlot(generation,0,active,nativeStarted,
                    connectedPosted,status3Attempted,endPosted,disconnectRequested,attachCreated,nowNs));
        } else {
            pushRetiringLocked(new SessionSlot(generation,1,active,nativeStarted,
                    connectedPosted,status3Attempted,endPosted,disconnectRequested,attachCreated,nowNs));
        }
    }
    boolean hasRetiringWirelessLocked() {
        for(int i=0;i<retiring.size();i++) {
            if(retiring.get(i).transport==1)return true;
        }
        return false;
    }
    SessionSlot pickRetiringLocked(int transport) {
        pruneExpiredRetiringLocked(monoNs());
        for(int i=0;i<retiring.size();i++) {
            if(retiring.get(i).transport==transport)return retiring.get(i);
        }
        return null;
    }
    void retireSlotLocked(SessionSlot slot) {
        retiring.remove(slot);
        enqueueSlotOwedEndLocked(slot);
    }
    boolean hasOwedEndForLocked(Peer peer) {
        if(peer==null)return false;
        for(int i=0;i<owedEnds.size();i++) {
            Peer existing=owedEnds.get(i).peer;
            if(existing==peer||(existing.generation==peer.generation&&existing.user==peer.user&&same(existing.address,peer.address)))return true;
        }
        return false;
    }
    void syncPendingEndLocked() {
        if(owedEnds.isEmpty()) { pendingEnd=null;pendingEndSuperseded=false; }
        else { pendingEnd=owedEnds.get(0).peer;pendingEndSuperseded=owedEnds.get(0).superseded; }
    }
    void enqueueOwedEndLocked(OwedEnd entry) {
        if(entry==null||entry.peer==null||hasOwedEndForLocked(entry.peer))return;
        while(owedEnds.size()>=MAX_OWED_ENDS)owedEnds.remove(0);
        owedEnds.add(entry);
        syncPendingEndLocked();
    }
    void markOwedEndsSupersededLocked() {
        for(int i=0;i<owedEnds.size();i++)owedEnds.get(i).superseded=true;
        syncPendingEndLocked();
    }
    void dropSamePeerOwedEndsLocked(Peer peer) {
        if(peer==null)return;
        for(int i=owedEnds.size()-1;i>=0;i--) {
            Peer existing=owedEnds.get(i).peer;
            if(existing.user==peer.user&&same(existing.address,peer.address))owedEnds.remove(i);
        }
        syncPendingEndLocked();
    }
    void clearWirelessReservationsLocked() {
        if(pendingAttempt!=null)pendingAttempt.state=ATTEMPT_REVOKED;
        if(activeAttempt!=null)activeAttempt.state=ATTEMPT_REVOKED;
        if(deferredAttempt!=null)deferredAttempt.state=ATTEMPT_REVOKED;
        pendingAttempt=null;connectRequest=null;
        activeAttempt=null;explicitConnect=null;
        deferredAttempt=null;
        fallback=null;handshake=null;pendingHandshake=null;cancelTarget=null;held=null;
        sessionOriginUser=-1;pendingOriginUser=-1;
        queueToken=new Object();
    }
    void revokePendingAttempt(Attempt attempt) {
        if(attempt==null)return;
        synchronized(this) {
            if(pendingAttempt==attempt) {
                attempt.state=ATTEMPT_REVOKED;
                pendingAttempt=null;
                connectRequest=null;
            }
        }
    }
    void revokePendingByPeer(Peer peer) {
        if(peer==null)return;
        synchronized(this) {
            if(pendingAttempt!=null&&pendingAttempt.peer==peer) {
                pendingAttempt.state=ATTEMPT_REVOKED;
                pendingAttempt=null;
                connectRequest=null;
            } else if(connectRequest==peer) {
                connectRequest=null;
            }
        }
    }
    boolean promoteDeferredLocked() {
        Attempt def=deferredAttempt;
        if(def==null)return false;
        deferredAttempt=null;
        Peer p=def.peer;
        Peer nextPeer=new Peer(p.address,p.deviceId,p.mac,p.name,p.user,generation,p.learned);
        Attempt nextAttempt=new Attempt(def.id,nextPeer,def.createdNs,ATTEMPT_VERIFYING);
        pendingAttempt=nextAttempt;
        connectRequest=nextPeer;
        return true;
    }
    public static void created(CarPlayService cp) {
        clearBtAttachPending();
        DanpungProjectionOwner value=owner(cp);
        if(value==null) {
            synchronized(THEME_LIFECYCLE) {
                if(current!=null)return;
                ownerlessThemeEpoch=new Object();
                try { kr.danpung.cpc.DanpungTheme.created(); } catch(Throwable error) { log("theme unavailable"); }
            }
            return;
        }
        Peer cancelled=null;boolean carried=false,rescued=false;
        ScreenSample offered=value.screenChannel==null?null:value.screenChannel.read();
        value.stopDropped();
        int cycle=WirelessPolicy.powerCycle();
        int createdUser=-1;
        try { createdUser=value.user(); } catch(Exception ignored) { }
        long nowNs=monoNs();
        synchronized(THEME_LIFECYCLE) {
            synchronized(value) {
                if(value.closing||current!=value)return;
                value.themeEpoch=new Object();
                if(value.fallback!=null) { value.fallback=null;rescued=true; }
                if(value.carryEndLocked())carried=true;
                else if(value.shouldRetirePreviousLocked(nowNs)) {
                    value.retirePreviousLocked(nowNs);
                }
                value.markOwedEndsSupersededLocked();
                value.hudNext=null;
                resetCallStateCache();
                value.cancelRouteLocked();
                value.generation++;value.createdAtNs=nowNs;value.createdSeen=true;
                value.returnToken=null;value.wirelessCycle=cycle;
                value.bindScreenLocked(offered);
                value.nativeStarted=false;value.nativeFinalized=false;value.nativeWired=Bridge.sUsb;
                value.connectedPosted=false;value.endPosted=false;value.failedFinalizeOwed=false;
                value.readyPosted=false;value.status3Attempted=false;value.status3Confirmed=false;value.confirmedBindGen=-1L;
                value.currentEndTries=0L;value.currentEndRetryArmed=false;
                value.disconnectRequested=false;
                value.retiredDuringGen=-1L;value.retiredDuringAtNs=0L;
                value.ambiguousFinalizeGen=-1L;value.ambiguousRecheckTries=0L;value.ambiguousRecheckArmed=false;
                value.pendingAmbiguousFinalizeGen=-1L;value.unattributedStatusEndGen=-1L;value.activeEndAttributed=false;
                int pendOrigin=value.pendingOriginUser;value.pendingOriginUser=-1;
                value.active=null;value.handshake=null;value.sessionOriginUser=-1;
                if(value.nativeWired) {
                    value.wiredGen=value.generation;
                    value.clearWirelessReservationsLocked();
                    if(BtRetention.RETAIN_BT) BtRetention.wirelessEndNs=-1L;
                } else {
                    value.wiredGen=-1L;
                    value.attachCreated=true;value.attachEnded=false;value.detachSent=false;
                    if(value.pendingAttempt!=null)value.pendingAttempt.state=ATTEMPT_REVOKED;
                    value.pendingAttempt=null;value.connectRequest=null;
                    value.handshake=value.pendingHandshake;
                    if(value.handshake==null&&value.explicitConnect!=null&&value.explicitConnect.learned)
                        value.handshake=value.explicitConnect.address;
                    if(value.explicitConnect!=null) {
                        Peer peer=value.explicitConnect;
                        Peer rebound=new Peer(peer.address,peer.deviceId,peer.mac,peer.name,peer.user,value.generation,peer.learned);
                        value.explicitConnect=rebound;
                        if(value.activeAttempt!=null)value.activeAttempt=new Attempt(value.activeAttempt.id,rebound,value.activeAttempt.createdNs,ATTEMPT_APPROVED);
                        if(value.activeAttempt!=null)value.selectedAutoGeneration=value.generation;
                        value.sessionOriginUser=rebound.user;
                        if(value.blocked.containsKey(peer.key())||value.deleted.containsKey(peer.address))cancelled=rebound;
                    } else if(pendOrigin>=0) {
                        value.sessionOriginUser=pendOrigin;
                    } else if(createdUser>=0) {
                        value.sessionOriginUser=createdUser;
                    }
                    value.pendingHandshake=null;
                }
            }
            try { kr.danpung.cpc.DanpungTheme.created(); } catch(Throwable error) { log("theme unavailable"); }
        }
        if(carried)log("r4 previous session end carried into new native epoch");
        if(rescued)log("cp fallback session created");
        if(cancelled!=null)value.postStop(3,cancelled,WHY_REFUSED_SESSION);
        else if(carried)value.post(0,null);
    }
    /** Keeps the owed end of the current published, natively finalized session
     * before a generation bump would invalidate its queued end work. */
    boolean carryEndLocked() {
        if(active==null||(!connectedPosted&&!status3Attempted)||endPosted||!nativeFinalized||endSubmitting==active)return false;
        if(currentEndTries>=END_MAX_TRIES)return false;
        boolean uncertain=false;
        if(!connectedPosted&&status3Attempted)uncertain=true;
        enqueueOwedEndLocked(new OwedEnd(active,true,uncertain,currentEndTries));
        endPosted=true;
        return true;
    }
    /** Fresh CP-channel handshake only. Never consult persisted ev6LastBtId. */
    public static void handshake(String address) {
        DanpungProjectionOwner value=current;
        if(value==null||!BluetoothAdapter.checkBluetoothAddress(normal(address)))return;
        int originUser=-1;
        try { originUser=value.user(); } catch(Exception ignored) { }
        synchronized(value) {
            if(value.closing||value.nativeStarted&&!value.nativeFinalized)return;
            if(value.createdSeen&&!value.nativeFinalized&&!value.nativeWired&&!Bridge.sUsb) {
                value.handshake=normal(address);
                if(value.sessionOriginUser<0&&originUser>=0)value.sessionOriginUser=originUser;
            } else {
                value.pendingHandshake=normal(address);
                if(value.pendingOriginUser<0&&originUser>=0)value.pendingOriginUser=originUser;
            }
        }
    }
     
    public static String cpClientAddress(String fallback) {
        clearBtAttachPending();
        DanpungProjectionOwner value=current;
        String chosen=null;
        if(value!=null) {
            synchronized(value) {
                if(!value.closing) {
                    if(value.explicitConnect!=null&&value.explicitConnect.generation==value.generation)chosen=value.explicitConnect.address;
                    else if(value.active!=null&&!value.nativeFinalized)chosen=value.active.address;
                    else if(value.createdSeen&&!value.nativeFinalized&&present(value.handshake))chosen=value.handshake;
                }
            }
        }
        if(chosen==null) { handshake(fallback);return fallback; }
        handshake(chosen); 
        if(!same(chosen,fallback))log("r4 CarPlay-channel handover uses owner peer, not stale bridge address");
        return chosen;
    }
    /** A new SPP bootstrap owns a new queue token. Native created alone does
     * not replace it: a legitimate component-5 handover can already be queued.
     */
    public static void bootstrap(String address) {
        DanpungProjectionOwner value=current;
        if(value==null)log("bootstrap silent no owner");
        if(value==null||!BluetoothAdapter.checkBluetoothAddress(normal(address)))return;
        int originUser=-1;
        try { originUser=value.user(); } catch(Exception ignored) { }
        synchronized(value) {
            value.attachAt=monoNs();value.attachCreated=false;value.attachEnded=false;value.detachSent=false;
            value.heldAttach=null;
            if(value.closing||value.nativeStarted&&!value.nativeFinalized)return;
            value.queueToken=new Object();
            if(value.createdSeen&&!value.nativeFinalized&&!value.nativeWired&&!Bridge.sUsb) {
                value.handshake=normal(address);
                if(value.sessionOriginUser<0&&originUser>=0)value.sessionOriginUser=originUser;
            } else {
                // Native details of the session this attach starts come after this point, so a copy
                // still held is a late one from the session before.
                value.pendingHandshake=normal(address);value.pendingOriginUser=originUser;value.held=null;
            }
        }
    }
    public static Object queueToken() {
        DanpungProjectionOwner value=current;if(value==null)return null;
        synchronized(value) { return value.queueToken; }
    }
    public static boolean allowQueued(String address,Object token,int component) {
        DanpungProjectionOwner value=current;
        if(value==null)return token==null;
        synchronized(value) {
            // A selection or a late end replaces the token of queued work. The postponed attach would already have
            // been sent by then, so it is checked under the current token. Only a new bootstrap takes its place.
            if(token!=null&&token==value.heldAttach)token=value.queueToken;
            if(value.closing||token!=null&&token!=value.queueToken)return false;
        }
        int user=-1;boolean paired=false;String normalized=normal(address);
        try { user=value.user();paired=value.paired(normalized); }
        catch(Exception error) { log("queued peer unavailable"); }
        boolean checkAa=false,earlyBuffered=false;
        synchronized(value) {
            if(current!=value||value.closing||token!=null&&token!=value.queueToken)return false;
            if(paired&&value.autoAllowedLocked(normalized,user)) {
                if(!value.explicitApprovedForLocked(normalized,user)&&!value.sessionActiveLocked())checkAa=true;
            } else if(paired&&value.bufferEarlySppLocked(normalized,user)) {
                earlyBuffered=true;
            }
        }
        if(earlyBuffered) {
            log("cp early queued spp buffered while selection verifying");
            return false;
        }
        boolean aaActive=checkAa&&isAaProjectionActive();
        boolean skippedAa=false,buffered=false,fresh=false;
        synchronized(value) {
            if(current!=value||value.closing||token!=null&&token!=value.queueToken)return false;
            if(paired&&value.autoAllowedLocked(normalized,user)) {
                if(aaActive&&!value.explicitApprovedForLocked(normalized,user)&&!value.sessionActiveLocked()) {
                    if(value.freshBondApprovedLocked(normalized,user))fresh=true;
                    else if(value.bufferEarlySppLocked(normalized,user))buffered=true;
                    else { value.lastBlockedPeer=normalized;skippedAa=true; }
                } else return true;
            }
        }
        if(fresh) { log(FRESH_BOND_AA_LINE);return true; }
        synchronized(value) {
            if(current!=value||value.closing||token!=null&&token!=value.queueToken)return false;
            // Never clear a newer token's flags or an actual native session.
            if(token!=null&&!value.nativeStarted&&!value.createdSeen&&same(address,Bridge.sAddr)) {
                if(component==4) { Bridge.sSession=false;clearBtAttachPending(); }
                else if(component==5) { Bridge.sCpClient=false;Bridge.sCpConnected=false; }
            }
        }
        if(buffered)log("cp early queued spp buffered while selection verifying");
        else if(skippedAa)log("cp queued attach skipped while aa active");
        return false;
    }
    /** Bridge$2 after allowQueued. True: do not send BT_ATTACHED in this run. The same runnable is posted again while
     * the theme reply can still get ready, never a sleep, and goes through allowQueued each time. One second at most,
     * counted from the phone's arrival in bootstrap(). An attach whose phone left, or whose place a wired or native
     * session took during the wait, is dropped. Any doubt sends it at once. */
    public static boolean holdAttach(Runnable attach,String address,Object token) {
        DanpungProjectionOwner value=current;
        if(value==null||token==null)return false;
        boolean soon=false;
        try { soon=kr.danpung.cpc.DanpungTheme.attachMayWait(); } catch(Throwable error) { log("theme unavailable"); }
        boolean held,wait=false,drop=false,refused=false;long age;
        synchronized(value) {
            held=value.heldAttach==token;
            age=monoNs()-value.attachAt;
            boolean live=Bridge.sSession&&same(address,Bridge.sAddr);
            if(held&&(!live||Bridge.sUsb||Bridge.sCpClient||Bridge.sCpWireless)) {
                drop=true;
                if(live) { Bridge.sSession=false;clearBtAttachPending(); }
            } else wait=soon&&value.worker!=null&&age>=0L&&age<=ATTACH_HOLD_NS-ATTACH_HOLD_STEP_MS*1000000L;
            value.heldAttach=wait?token:null;
        }
        if(wait) {
            // In stock order the send itself starts the hotspot. The wait must not make that later.
            if(!held)try { Context context=Bridge.context();if(context!=null)Bridge.ensureHotspot(context); }
            catch(Throwable error) { /* the send itself tries again */ }
            if(value.worker.postDelayed(attach,ATTACH_HOLD_STEP_MS))return true;
            refused=true;
            synchronized(value) { if(value.heldAttach==token)value.heldAttach=null; }
        }
        try { kr.danpung.cpc.DanpungTheme.attachHeld(age/1000000L,held,drop?3:refused?4:!held?0:soon?2:1); }
        catch(Throwable error) { log("theme unavailable"); }
        return drop;
    }
    public static void details(CarPlayService cp,String deviceId,String mac,String model,byte[] bytes) {
        DanpungProjectionOwner value=owner(cp);
        if(value==null) { log("details silent 1");return; }
        if(!present(deviceId)) { log("details silent 2");return; }
        long epoch;synchronized(value) { epoch=value.finals; }
        value.attribute(new Held(deviceId,mac,model,bytes,epoch));
    }
    /** Keeps a copy that may still become attributable; retryDetails runs it again. Details carry no
     * session identity, so a copy from before a finalize must not reach the next session. */
    void hold(Held input,String reason) {
        synchronized(this) { if(input.finals==finals)held=input; }
        log(reason);
    }
     
    void retryDetails() {
        Held input;boolean spent=false;
        synchronized(this) {
            input=held;
            if(input==null||!createdSeen||nativeFinalized)return;
            held=null;
            if(active!=null)return;
            if(input.tries>=DETAILS_RETRIES)spent=true;
            else input.tries+=1L;
        }
        if(spent) { log("details silent 12");return; }
        attribute(input);
    }
    /** null when the epoch still accepts details, else its fixed line. */
    String epochLocked(long token) {
        if(!validLocked(token))return "details silent 7";
        if(!createdSeen)return "details silent 6";
        if(nativeFinalized)return "details silent 8";
        return null;
    }
    void attribute(Held input) {
        DanpungProjectionOwner value=this;
        String deviceId=input.deviceId,mac=input.mac,model=input.model;byte[] bytes=input.bytes;
        try {
            long token;String address;boolean refused=false,foreign=false,blockedSession=false,created,wired=false,freshAa=false;Peer cancel,recentBlocked,ending=null;String why;
            synchronized(value) {
                if(value.nativeWired) { value.held=null;wired=true; }
                token=value.generation;address=value.handshake;cancel=value.cancelTarget;recentBlocked=value.blockedEnded;created=value.createdSeen;
            }
            if(wired)return;
            if(!created) { hold(input,"details silent 6");return; }
            
            if(!present(address)&&cancel!=null&&cancel.learned&&same(deviceId,cancel.deviceId))address=cancel.address;
            if(!present(address)&&recentBlocked!=null&&present(recentBlocked.deviceId)&&same(deviceId,recentBlocked.deviceId))address=recentBlocked.address;
            int user=value.user();
            if(user<0) { hold(input,"details silent 3");return; }
            if(!present(address)) { hold(input,"details silent 4");return; }
            if(!value.paired(address)) { hold(input,"details silent 5");return; }
            String name=bytes==null?model:new String(bytes,"UTF-8");
            synchronized(value) {
                if(value.nativeWired) { value.held=null;return; }
                why=value.epochLocked(token);
                if(why==null&&value.deleted.containsKey(address))why="details silent 9";
                if(why==null&&value.active!=null)why="details silent 10"; // One immutable identity per created epoch.
                if(why==null) {
                    Peer late=value.cancelTarget;
                    if(late!=null&&value.explicitConnect==null&&late.user==user&&same(address,late.address)
                            &&(!late.learned||same(deviceId,late.deviceId))) {
                        
                        value.active=new Peer(address,deviceId,mac,name,user,token,late.learned);
                        value.blocked.put(value.active.key(),Boolean.TRUE);value.cancelTarget=null;ending=value.active;
                    } else if(value.explicitConnect==null&&value.blocked.containsKey(user+":"+address)) {
                        
                        value.active=new Peer(address,deviceId,mac,name,user,token);
                        ending=value.active;blockedSession=true;
                    } else {
                        
                        for(Peer other:value.known.values())
                            if(other.user==user&&!same(other.address,address)&&same(deviceId,other.deviceId)) { foreign=true;break; }
                    }
                }
            }
            if(why!=null) { log(why);return; }
            if(ending!=null) {
                log(blockedSession?"cp blocked peer reconnected unsolicited; ending native session":"r4 cancelled explicit target started late; ending its native session");
                value.postStop(3,ending,blockedSession?WHY_BLOCKED_RETURNED:WHY_CANCELLED_LATE);return;
            }
            if(foreign) { log("r4 native identity belongs to another learned phone; session not attributed");return; }
            boolean checkAa=false;
            synchronized(value) {
                if(value.explicitConnect==null)checkAa=true;
            }
            boolean aaActive=checkAa&&isAaProjectionActive();
            boolean aaSkipped=false;
            synchronized(value) {
                if(value.nativeWired) { value.held=null;return; }
                why=value.epochLocked(token);
                if(why==null&&value.active!=null)why="details silent 10";
                if(why==null&&value.deleted.containsKey(address))why="details silent 9";
                if(why==null&&value.sessionOriginUser>=0&&value.sessionOriginUser!=user) {
                    value.held=null;why="details silent 13";
                }
                if(why==null&&value.explicitConnect!=null) {
                    if(value.explicitConnect.user!=user) { value.held=null;why="details silent 13"; }
                    else if(!same(address,value.explicitConnect.address)
                            ||value.explicitConnect.learned&&!same(deviceId,value.explicitConnect.deviceId))why="details silent 11";
                }
                if(why==null) {
                    if(value.explicitConnect==null) {
                        
                        // not attribute this native identity to a learned peer.
                        Peer learned=value.known.get(user+":"+address);
                        if(learned!=null&&present(learned.deviceId)&&!same(deviceId,learned.deviceId))refused=true;
                        else if(aaActive&&value.freshBondApprovedLocked(normal(address),user)) {
                            // The phone the user paired just now: the same as an explicit tap of it.
                            value.selectedAutoGeneration=token;freshAa=true;
                        } else if(aaActive) {
                            value.aaSuppressedGen=token;value.held=null;value.lastBlockedPeer=normal(address);aaSkipped=true;
                        }
                    }
                    if(!refused&&!aaSkipped) { value.active=new Peer(address,deviceId,mac,name,user,token);value.held=null; }
                }
            }
            if(why!=null) { log(why);return; }
            if(refused) { log("r4 native identity differs from learned peer; session not attributed");return; }
            if(aaSkipped) { log("cp unsolicited wireless details skipped while aa active");value.postStop(18,null,WHY_AA_AT_DETAILS);return; }
            if(freshAa)log(FRESH_BOND_AA_LINE);
            value.post(0,null);
        } catch(Exception error) { hold(input,"details unavailable"); }
    }
    public static void started(CarPlayService cp,int transport) {
        DanpungProjectionOwner value=owner(cp);
        if(value==null) {
            synchronized(THEME_LIFECYCLE) {
                if(current!=null)return;
                ownerlessThemeEpoch=new Object();
                if(BtRetention.RETAIN_BT && transport!=1) BtRetention.wirelessEndNs=-1L;
                try { kr.danpung.cpc.DanpungTheme.started(transport); } catch(Throwable error) { log("theme unavailable"); }
            }
            return;
        }
        boolean checkUnsolicited=false,dropStop=false;long token=0L;long startedGen=0L;int startedProfile=0;
        synchronized(THEME_LIFECYCLE) {
            synchronized(value) {
                if(value.closing||current!=value)return;
                value.themeEpoch=new Object();
                startedGen=value.generation;
                if(transport==1) {
                    startedProfile=THEME_NEG_PROF.start(startedGen,mapDiagProfile());
                    value.cancelWiredClearRetryLocked();
                    value.nativeWired=false;value.wiredGen=-1L;value.nativeStarted=true;value.nativeFinalized=false;
                    value.ambiguousFinalizeGen=-1L;value.ambiguousRecheckTries=0L;value.ambiguousRecheckArmed=false;
                    value.pendingAmbiguousFinalizeGen=-1L;value.unattributedStatusEndGen=-1L;value.activeEndAttributed=false;
                    value.startedAt=System.nanoTime();
                    if(value.explicitConnect==null&&!value.connectedPosted&&!value.disconnectRequested) {
                        checkUnsolicited=true;token=value.generation;
                    }
                } else {
                    if(BtRetention.RETAIN_BT) BtRetention.wirelessEndNs=-1L;
                    if (value.subscription != null || value.requestedSubscription != null) value.cancelRouteLocked();
                    value.nativeWired=true;value.wiredGen=value.generation;value.nativeStarted=false;value.active=null;
                    value.clearWirelessReservationsLocked();
                    dropStop=value.stopPeer!=null;
                }
            }
            try { kr.danpung.cpc.DanpungTheme.started(transport); } catch(Throwable error) { log("theme unavailable"); }
        }
        if(transport==1)emitThemeNeg(cp,startedGen,startedProfile);
        if(dropStop)value.stopDropped();
        if(checkUnsolicited&&isAaProjectionActive()) {
            boolean abort=false,fresh=false;
            synchronized(value) {
                if(value.validLocked(token)&&value.freshBondSessionLocked()) {
                    value.selectedAutoGeneration=token;fresh=true;
                } else if(value.validLocked(token)&&value.explicitConnect==null
                        &&!value.connectedPosted&&!value.disconnectRequested&&!value.nativeWired&&!Bridge.sUsb) {
                    value.aaSuppressedGen=token;value.active=null;value.held=null;
                    if(present(value.handshake))value.lastBlockedPeer=value.handshake;
                    abort=true;
                }
            }
            if(fresh)log(FRESH_BOND_AA_LINE);
            if(abort) {
                log("cp unsolicited wireless start aborted while aa active");
                value.postStop(18,null,WHY_AA_AT_START);return;
            }
        }
        value.post(0,null);
    }
    private static int disconnectState(CarPlayService cp) {
        DanpungProjectionOwner value=owner(cp);
        if(value==null)return -1;
        synchronized(value) {
            if(value.closing)return -1;
            if(value.disconnectRequested||value.stopPeer!=null||value.cancelTarget!=null)return 1;
            return 0;
        }
    }
    /** Stock's onSessionFailed, before the end it causes: cpsessx ce=1. By name, as the theme class is optional. */
    static void noteThemeSessionFailed() {
        try { Class.forName("kr.danpung.cpc.DanpungTheme").getMethod("noteSessionFailed").invoke(null); }
        catch(Throwable unavailable) { }
    }
    // Serialize theme creation/start with the final drain, including the second overlap
    // decrement and the climate close. Take this lock before the owner monitor, never in
    // the reverse order. No owner monitor is held across theme or climate callbacks.
    static final Object THEME_LIFECYCLE=new Object();
    volatile Object themeEpoch=new Object();
    static volatile Object ownerlessThemeEpoch=new Object();

    static boolean themeEndCurrent(ThemeNegEnd end) {
        DanpungProjectionOwner value=current;
        return value==end.owner&&(value==null?ownerlessThemeEpoch:value.themeEpoch)==end.epoch;
    }
    static void notifyThemeClimateAllEnded(int transport,int ownerDisconnect,Object service,ThemeNegEnd themeEnd,boolean failed) {
        // Even without an attached owner the theme worker can receive a new create/start
        // while the previous end is waiting for diagnostics or the appearance lock.
        if(themeEnd==null) {
            synchronized(THEME_LIFECYCLE) {
                if(current!=null)return;
                themeEnd=new ThemeNegEnd(null,0L,mapDiagProfile());
                if(failed)noteThemeSessionFailed();
            }
        }
        // Both diagnostics and the appearance lock can stall. Retain the retiring
        // generation's log even if a newer session starts before we reach the drain.
        clearInitialNightModeForEnd(themeEnd);
        if(transport==1)emitThemeNeg(service,themeEnd.generation,themeEnd.profile);
        if(!themeEndCurrent(themeEnd))return;
        // Query the foreground and audio services without holding the lifecycle lock.
        ResumeIntent ended=transport==1||transport==2 ? AutoCarPlay.captureEnding(themeEnd) : null;
        synchronized(THEME_LIFECYCLE) {
            if(!themeEndCurrent(themeEnd))return;
            resetCallStateCache();
            AutoCarPlay.commitNativeEnd(ownerDisconnect,ended);
            try {
                // Once the last generation is confirmed, drain both possible overlap holds.
                if(!kr.danpung.cpc.DanpungTheme.finishCurrent(transport,ownerDisconnect)) {
                    kr.danpung.cpc.DanpungTheme.finishCurrent(transport,ownerDisconnect);
                }
            } catch(Throwable error) { log("theme unavailable"); }
            try { kr.danpung.cpc.DanpungClimate.finalized(transport); }
            catch(Throwable error) { log("climate unavailable"); }
            if(BtRetention.RETAIN_BT && transport==1) BtRetention.wirelessEndNs=ownerDisconnect==1?-1L:System.nanoTime();
            if(failed)clearBridgeOnSessionFailed();
        }
    }
    int dipoConnectStatusSafe() {
        try {
            Object dipo=service.getSystemService("dipo");
            if(dipo==null)return DIPO_CONN_UNKNOWN;
            Object raw=DiPOManager.class.getMethod("getDiPOConnectStatus").invoke(dipo);
            if(raw instanceof Integer) {
                int val=((Integer)raw).intValue();
                if(val>=DIPO_CONN_DISCONNECTED&&val<=DIPO_CONN_FINALIZED)return val;
            }
            return DIPO_CONN_UNKNOWN;
        } catch(Throwable error) { return DIPO_CONN_UNKNOWN; }
    }
    static boolean isDipoEnded(int connStatus) {
        if(connStatus==DIPO_CONN_DISCONNECTED||connStatus==DIPO_CONN_FINALIZED)return true;
        return false;
    }
    boolean isActiveEndAttributedLocked() {
        if(activeEndAttributed)return true;
        if(disconnectRequested||stopPeer!=null||cancelTarget!=null)return true;
        if("1".equals(sysProp(PROP_CP_STOPPING)))return true;
        return false;
    }
    boolean hasLiveActiveControllerLocked() {
        if(active==null||!present(active.deviceId))return false;
        if(controllers.containsKey(active.deviceId))return true;
        return false;
    }
    boolean finalizeWiredLocked() {
        SessionSlot retired=pickRetiringLocked(0);
        if(retired!=null) {
            if(nativeWired&&!Bridge.sUsb) {
                for(int i=retiring.size()-1;i>=0;i--) {
                    if(retiring.get(i).transport==0)retiring.remove(i);
                }
                finals+=1L;held=null;
                nativeWired=false;createdSeen=false;wiredGen=-1L;
                return true;
            }
            retireSlotLocked(retired);
            return false;
        }
        if(nativeWired) {
            finals+=1L;held=null;
            nativeWired=false;createdSeen=false;wiredGen=-1L;
            return true;
        }
        if(!createdSeen&&active==null&&explicitConnect==null) {
            finals+=1L;held=null;
            return true;
        }
        return false;
    }
    static void clearBridgeOnSessionFailed() {
        try {
            Bridge.class.getMethod("onCpSessionFinalized",Integer.TYPE).invoke(null,Integer.valueOf(2));
        } catch(Throwable ignored) { }
    }
    Peer finishActiveWirelessLocked(boolean allowPromote) {
        boolean intentional=disconnectRequested||stopPeer!=null||cancelTarget!=null;
        finals+=1L;held=null;
        if(attachCreated)attachEnded=true;
        if(!connectedPosted&&explicitConnect!=null&&explicitConnect.generation==generation) {
            explicitConnect=null;activeAttempt=null;fallback=null;
        }
        Peer promoted=null;
        if(allowPromote&&!connectedPosted&&deferredAttempt!=null&&promoteDeferredLocked()) {
            promoted=connectRequest;
        }
        hudNext=null;
        cancelRouteLocked();
        cancelScreenLocked();
        nativeFinalized=true;nativeStarted=false;nativeWired=false;createdSeen=false;
        ambiguousFinalizeGen=-1L;ambiguousRecheckTries=0L;ambiguousRecheckArmed=false;
        pendingAmbiguousFinalizeGen=-1L;unattributedStatusEndGen=-1L;activeEndAttributed=false;
        sessionOriginUser=-1;pendingOriginUser=-1;
        handshake=null;pendingHandshake=null;cancelTarget=null;
        endQueueLocked(intentional);
        return promoted;
    }
    private void endQueueLocked(boolean intentional) {
        boolean recover=!intentional&&connectedPosted&&active!=null&&active.generation==generation
                &&wirelessCycle>=0&&wiredGen!=generation;
        queueToken=new Object();
        returnToken=recover?queueToken:null;
        returnCheckPosted=false;
    }

    private boolean canReturnLocked(Peer peer,Object token) {
        return peer!=null&&token!=null&&token==queueToken&&token==returnToken&&peer==active
                &&validLocked(peer.generation)&&nativeFinalized&&!nativeStarted&&!createdSeen&&!nativeWired
                &&explicitConnect==null&&connectRequest==null&&pendingAttempt==null&&deferredAttempt==null
                &&!disconnectRequested&&stopPeer==null&&cancelTarget==null&&autoAllowedLocked(peer.address,peer.user)
                &&!Bridge.sSession&&!Bridge.sCpClient&&!Bridge.sCpConnected&&!Bridge.sCpWireless&&!Bridge.sUsb
                &&(Bridge.sAddr==null||same(peer.address,Bridge.sAddr));
    }

    // The HFP callback's delayed check found SPP already open, but there
    // was no new SPP_UP to start iAP2. Use the original queue identity.
    public static void returnWithSpp(String address,Object token) {
        DanpungProjectionOwner value=current;
        if(value==null)return;
        Peer peer;
        synchronized(value) {
            peer=value.active;
            if(!value.canReturnLocked(peer,token)||!same(peer.address,address))return;
        }
        value.tryReturnSpp(peer,token);
    }

    // Component 4 can close after onUsbGone skipped its check because the
    // previous attach was still live. Schedule at most one equivalent check.
    public static void afterBtDetach() {
        DanpungProjectionOwner value=current;
        if(value==null)return;
        Peer peer;
        synchronized(value) {
            peer=value.active;
            if(value.returnCheckPosted||!value.canReturnLocked(peer,value.returnToken))return;
            value.returnCheckPosted=true;
        }
        value.postDelayedFor(peer.generation,OP_RETURN_SPP,peer,3000L);
    }

    private void tryReturnSpp(Peer peer,Object token) {
        try {
            int cycle;
            synchronized(this) {
                if(!canReturnLocked(peer,token))return;
                cycle=wirelessCycle;
            }
            if(Bridge.sBtcm==null||!Bridge.sBtcm.IbtcmIsSppConnectedDevice(peer.address)
                    ||user()!=peer.user||!paired(peer.address)||isAaProjectionActive()
                    ||!WirelessPolicy.permitsAuto(1,cycle))return;
            synchronized(this) {
                if(!canReturnLocked(peer,token))return;
                returnToken=null;
            }
            // Reuse the normal allowAuto and queued component-4 checks.
            Bridge.onSppUp(peer.address);
        } catch(Throwable unavailable) { log("cp return SPP unavailable"); }
    }

    public static void sessionFailed(CarPlayService cp) {
        DanpungProjectionOwner value=owner(cp);
        if(value==null) {
            notifyThemeClimateAllEnded(2,-1,cp,null,true);
            return;
        }
        long nowNs=monoNs();
        int action=0; // 0 no-op, 1 wired, 2 wireless-deferred-retiring, 3 wireless-immediate, 4 wireless-retiring-only
        int ownerDisconnect=0;
        boolean activeWired=false,stopped=false,detach=false;
        Peer promoted=null;
        ThemeNegEnd themeEnd=null;
        Object failedEpoch=value.themeEpoch;
        synchronized(value) {
            if(current!=value||value.themeEpoch!=failedEpoch)return;
            if(value.closing) {
                value.finals+=1L;value.held=null;
                action=0;
            } else if(value.nativeWired) {
                activeWired=value.finalizeWiredLocked();
                action=1;
            } else {
                value.pruneExpiredRetiringLocked(nowNs);
                if(!value.createdSeen&&!value.nativeStarted) {
                    SessionSlot retiredW=value.pickRetiringLocked(1);
                    if(retiredW!=null) {
                        ownerDisconnect=retiredW.disconnectRequested?1:0;
                        value.retireSlotLocked(retiredW);
                        value.retiredDuringGen=value.generation;
                        value.retiredDuringAtNs=nowNs;
                        if(value.failedFinalizeOwed&&value.nativeFinalized&&!value.hasRetiringWirelessLocked()) {
                            value.failedFinalizeOwed=false;
                            if(value.deferredAttempt!=null&&value.promoteDeferredLocked())promoted=value.connectRequest;
                            action=3;
                        } else {
                            action=4;
                        }
                    } else {
                        SessionSlot retiredU=value.pickRetiringLocked(0);
                        if(retiredU!=null) {
                            value.retireSlotLocked(retiredU);
                            action=0;
                        } else if(value.failedFinalizeOwed&&value.nativeFinalized&&!value.hasRetiringWirelessLocked()) {
                            value.failedFinalizeOwed=false;
                            if(value.deferredAttempt!=null&&value.promoteDeferredLocked())promoted=value.connectRequest;
                            action=3;
                        } else if(!value.nativeFinalized&&value.explicitConnect!=null) {
                            boolean activeExplicitStop=value.disconnectRequested||value.stopPeer!=null||value.cancelTarget!=null;
                            ownerDisconnect=activeExplicitStop?1:0;
                            if(ownerDisconnect==1)detach=value.takeExplicitDetachLocked();
                            if(value.stopPeer!=null)stopped=true;
                            promoted=value.finishActiveWirelessLocked(true);
                            value.failedFinalizeOwed=false;
                            action=3;
                        }
                    }
                } else if(!value.nativeFinalized) {
                    boolean activeExplicitStop=value.disconnectRequested||value.stopPeer!=null||value.cancelTarget!=null;
                    ownerDisconnect=activeExplicitStop?1:0;
                    if(ownerDisconnect==1)detach=value.takeExplicitDetachLocked();
                    if(value.stopPeer!=null)stopped=true;
                    if(value.hasRetiringWirelessLocked()) {
                        value.finishActiveWirelessLocked(false);
                        value.failedFinalizeOwed=true;
                        action=2;
                    } else {
                        promoted=value.finishActiveWirelessLocked(true);
                        value.failedFinalizeOwed=false;
                        action=3;
                    }
                }
            }
            if(action==3||activeWired)themeEnd=value.snapshotThemeNegEndLocked();
        }
        // The diagnostic callback may wait for CpLayoutDiag. It must not delay
        // attribution of the failure until a later session owns the service.
        synchronized(THEME_LIFECYCLE) {
            if(current==value&&value.themeEpoch==failedEpoch)noteThemeSessionFailed();
        }
        if(action==0)return;
        if(action==1) {
            if(activeWired)notifyThemeClimateAllEnded(0,-1,cp,themeEnd,false);
            return;
        }
        if(action==4) {
            value.post(0,null);
            return;
        }
        if(action==2) {
            if(stopped) {
                value.stopLine(5,-1);
                synchronized(value) { value.stopClearLocked(); }
            }
            if(detach)value.post(17,null);
            value.post(0,null);
            return;
        }
        notifyThemeClimateAllEnded(1,ownerDisconnect,value.service,themeEnd,true);
        if(stopped) {
            value.stopLine(5,-1);
            synchronized(value) { value.stopClearLocked(); }
        }
        if(detach)value.post(17,null);
        value.post(0,null);
        if(promoted!=null&&!value.postFor(promoted.generation,1,promoted))value.revokePendingByPeer(promoted);
    }
    void recheckAmbiguousFinalize(long token,boolean fromTimer) {
        Object checkedEpoch;
        synchronized(this) {
            if(!validLocked(token)||ambiguousFinalizeGen!=generation||nativeFinalized||nativeWired)return;
            checkedEpoch=themeEpoch;
        }
        int connStatus=dipoConnectStatusSafe();
        Peer promoted=null;boolean finalizedNow=false,scheduleNext=false,stopped=false,detach=false;
        int ownerDisconnect=0;
        ThemeNegEnd themeEnd=null;
        synchronized(this) {
            if(themeEpoch!=checkedEpoch||!validLocked(token)||ambiguousFinalizeGen!=generation||nativeFinalized||nativeWired)return;
            if(fromTimer)ambiguousRecheckArmed=false;
            boolean bAttributed=isActiveEndAttributedLocked();
            if(connStatus==DIPO_CONN_ACTIVATED&&!bAttributed) {
                ambiguousFinalizeGen=-1L;ambiguousRecheckTries=0L;ambiguousRecheckArmed=false;
                return;
            }
            boolean confirmedEnd=bAttributed;
            if(!confirmedEnd&&isDipoEnded(connStatus)) {
                if(unattributedStatusEndGen!=generation&&!hasLiveActiveControllerLocked())confirmedEnd=true;
            }
            if(confirmedEnd) {
                boolean activeExplicitStop=disconnectRequested||stopPeer!=null||cancelTarget!=null;
                ownerDisconnect=activeExplicitStop?1:0;
                if(ownerDisconnect==1)detach=takeExplicitDetachLocked();
                if(stopPeer!=null)stopped=true;
                promoted=finishActiveWirelessLocked(true);
                failedFinalizeOwed=false;
                themeEnd=snapshotThemeNegEndLocked();
                finalizedNow=true;
            } else {
                // Unknown (<0/null/exception), intermediate (1,2,3), or unattributed +0x30 write: preserve B.
                if(fromTimer) {
                    ambiguousRecheckTries+=1L;
                    if(ambiguousRecheckTries<AMBIGUOUS_RECHECK_MAX_TRIES) {
                        ambiguousRecheckArmed=true;
                        scheduleNext=true;
                    } else {
                        // Exhausted 3 bounded attempts without confirmation: finish as unconfirmed, B preserved.
                        ambiguousFinalizeGen=-1L;ambiguousRecheckTries=0L;ambiguousRecheckArmed=false;
                    }
                } else if(!ambiguousRecheckArmed&&ambiguousRecheckTries<AMBIGUOUS_RECHECK_MAX_TRIES) {
                    ambiguousRecheckArmed=true;
                    scheduleNext=true;
                }
            }
        }
        if(scheduleNext&&!postDelayedFor(token,OP_RECHECK_FINALIZE,null,AMBIGUOUS_RECHECK_DELAY_MS)) {
            synchronized(this) {
                if(validLocked(token)&&ambiguousFinalizeGen==generation) {
                    ambiguousRecheckArmed=false;ambiguousFinalizeGen=-1L;ambiguousRecheckTries=0L;
                }
            }
        }
        if(!finalizedNow)return;
        notifyThemeClimateAllEnded(1,ownerDisconnect,service,themeEnd,false);
        if(stopped) {
            stopLine(5,-1);
            synchronized(this) { stopClearLocked(); }
        }
        if(detach)post(17,null);
        post(0,null);
        if(promoted!=null&&!postFor(promoted.generation,1,promoted))revokePendingByPeer(promoted);
    }
    public static void finalized(CarPlayService cp,int transport) {
        DanpungProjectionOwner value=owner(cp);
        if(value==null) {
            notifyThemeClimateAllEnded(transport,-1,cp,null,false);
            return;
        }
        if(transport!=1) {
            ThemeNegEnd wiredEnd;
            synchronized(value) {
                if(!value.finalizeWiredLocked())return;
                value.cancelWiredClearRetryLocked();
                wiredEnd=value.snapshotThemeNegEndLocked();
            }
            notifyThemeClimateAllEnded(transport,-1,cp,wiredEnd,false);
            return;
        }
        // A status IPC can finish after the next created/started. At that point
        // the callback may only retire a slot that already existed at entry.
        long queriedGen;
        Object queriedEpoch;
        synchronized(value) {
            if(current!=value)return;
            queriedGen=value.generation;
            queriedEpoch=value.themeEpoch;
        }
        int connStatus=value.dipoConnectStatusSafe();
        boolean confirmedEnded=isDipoEnded(connStatus);
        long nowNs=monoNs();
        int action;
        long recheckGen=0L;
        int ownerDisconnect=-1;
        boolean unlocked=false,stopped=false,detach=false,alreadyFinal=false,drainFailedCleanup=false,owedCleanup=false;
        Peer promoted=null;
        ThemeNegEnd themeEnd=null;
        synchronized(value) {
            if(value.closing) {
                value.finals+=1L;value.held=null;
                action=0;
            } else {
                if(current!=value)return;
                boolean superseded=queriedGen!=value.generation||queriedEpoch!=value.themeEpoch;
                SessionSlot retired=value.pickRetiringLocked(1);
                if(superseded&&(retired==null||retired.generation>queriedGen))return;
                boolean activeExplicitStop=!value.nativeFinalized&&(value.disconnectRequested||value.stopPeer!=null||value.cancelTarget!=null);
                boolean recentRetired=false;
                if(value.retiredDuringGen==value.generation) {
                    long retiredAge=nowNs-value.retiredDuringAtNs;
                    if(retiredAge>=0L&&retiredAge<=RETIRED_DUP_WINDOW_NS)recentRetired=true;
                }
                boolean bAttributed=!value.nativeFinalized&&value.isActiveEndAttributedLocked();
                boolean safeConfirmedEnded=confirmedEnded;
                if(safeConfirmedEnded&&!bAttributed) {
                    if(value.unattributedStatusEndGen==value.generation||value.hasLiveActiveControllerLocked()) {
                        safeConfirmedEnded=false;
                    }
                }
                if(retired!=null&&(superseded||!activeExplicitStop||retired.disconnectRequested)) {
                    ownerDisconnect=retired.disconnectRequested?1:0;
                    value.retireSlotLocked(retired);
                    value.retiredDuringGen=value.generation;
                    value.retiredDuringAtNs=nowNs;
                    if(value.failedFinalizeOwed&&value.nativeFinalized&&!value.hasRetiringWirelessLocked()) {
                        value.failedFinalizeOwed=false;
                        drainFailedCleanup=true;
                        themeEnd=value.snapshotThemeNegEndLocked();
                        if(value.deferredAttempt!=null&&value.promoteDeferredLocked())promoted=value.connectRequest;
                    }
                    action=1;
                } else if(retired==null&&!value.nativeWired&&recentRetired
                        &&value.createdSeen&&!value.nativeFinalized
                        &&!bAttributed&&!safeConfirmedEnded) {
                    boolean alreadyArmed=value.ambiguousFinalizeGen==value.generation&&value.ambiguousRecheckArmed;
                    value.ambiguousFinalizeGen=value.generation;
                    value.pendingAmbiguousFinalizeGen=value.generation;
                    if(!alreadyArmed) {
                        value.ambiguousRecheckTries=0L;
                        value.ambiguousRecheckArmed=true;
                        recheckGen=value.generation;
                        action=2;
                    } else {
                        action=0;
                    }
                } else {
                    alreadyFinal=value.nativeFinalized;
                    owedCleanup=value.failedFinalizeOwed;
                    value.failedFinalizeOwed=false;
                    ownerDisconnect=activeExplicitStop?1:0;
                    value.finals+=1L;value.held=null;
                    if(ownerDisconnect==1)detach=value.takeExplicitDetachLocked();
                    if(value.attachCreated)value.attachEnded=true;
                    if(value.stopPeer!=null)stopped=true;
                    // after a posted status. A session that never published ends the lock here.
                    if(value.createdSeen&&!value.connectedPosted&&value.explicitConnect!=null
                            &&value.explicitConnect.generation==value.generation) {
                        value.explicitConnect=null;value.activeAttempt=null;value.fallback=null;unlocked=true;
                    }
                    if((owedCleanup||(value.createdSeen&&!value.connectedPosted))
                            &&value.deferredAttempt!=null&&value.promoteDeferredLocked()) {
                        promoted=value.connectRequest;
                    }
                    value.cancelRouteLocked();
                    value.cancelScreenLocked();
                    value.nativeFinalized=true;value.nativeStarted=false;value.nativeWired=false;value.createdSeen=false;
                    value.ambiguousFinalizeGen=-1L;value.ambiguousRecheckTries=0L;value.ambiguousRecheckArmed=false;
                    value.pendingAmbiguousFinalizeGen=-1L;value.unattributedStatusEndGen=-1L;value.activeEndAttributed=false;
                    value.sessionOriginUser=-1;value.pendingOriginUser=-1;
                    value.handshake=null;value.pendingHandshake=null;value.cancelTarget=null;
                    value.endQueueLocked(activeExplicitStop||value.wiredGen==value.generation);
                    themeEnd=value.snapshotThemeNegEndLocked();
                    action=3;
                }
            }
        }
        if(action==0)return;
        if(action==1) {
            if(drainFailedCleanup) {
                notifyThemeClimateAllEnded(1,ownerDisconnect,value.service,themeEnd,true);
                value.post(0,null);
                if(promoted!=null&&!value.postFor(promoted.generation,1,promoted))value.revokePendingByPeer(promoted);
                return;
            }
            // Retiring generation completed while Owner manages live/ended active state:
            // never close live DanpungTheme channels or run DanpungClimate.finalized here.
            value.post(0,null);
            return;
        }
        if(action==2) {
            if(!value.postFor(recheckGen,OP_RECHECK_FINALIZE,null)) {
                synchronized(value) {
                    if(value.validLocked(recheckGen)&&value.ambiguousFinalizeGen==value.generation) {
                        value.ambiguousRecheckArmed=false;value.ambiguousFinalizeGen=-1L;value.ambiguousRecheckTries=0L;
                    }
                }
            }
            return;
        }
        if(!alreadyFinal||owedCleanup) {
            notifyThemeClimateAllEnded(1,ownerDisconnect,value.service,themeEnd,owedCleanup);
        } else {
            clearInitialNightModeForEnd(themeEnd);
        }
        if(unlocked)log("cp explicit session ended unpublished; explicit lock released");
        if(stopped) {
            value.stopLine(5,-1);
            synchronized(value) { value.stopClearLocked(); }
        }
        if(detach)value.post(17,null);
        value.post(0,null);
        if(promoted!=null&&!value.postFor(promoted.generation,1,promoted))value.revokePendingByPeer(promoted);
    }
    /** Injected AFTER the original DiPOManager.setDiPOConnectStatus call. */
    public static void status(Context context,int status) {
        DanpungProjectionOwner value=current;
        if(value==null)return;
        synchronized(value) {
            if(!value.closing) {
                if(status==4) {
                    value.unattributedStatusEndGen=-1L;
                } else if((status==5||status==0)&&!value.nativeFinalized&&!value.nativeWired
                        &&!value.isActiveEndAttributedLocked()
                        &&(value.retiredDuringGen==value.generation
                            ||value.ambiguousFinalizeGen==value.generation
                            ||value.pendingAmbiguousFinalizeGen==value.generation)) {
                    value.unattributedStatusEndGen=value.generation;
                }
            }
        }
        value.post(0,null);
    }
    public static void destroyed(CarPlayService cp) {
        if(cp!=null)try { kr.danpung.cpc.DanpungTheme.detach(cp); } catch(Throwable error) { log("theme unavailable"); }
        DanpungProjectionOwner value=owner(cp);if(value!=null)value.stop();
    }
     
    public static void controllerAdded(CarPlayService cp,String id) { controller(cp,id,1L); }
    public static void controllerRemoved(CarPlayService cp,String id) { controller(cp,id,2L); }
    public static void controllerDeactivated(CarPlayService cp,String id) { controller(cp,id,3L); }
    static void controller(CarPlayService cp,String id,long event) {
        try {
            DanpungProjectionOwner value=owner(cp);if(value==null)return;
            String key=id==null?"":id;Peer wake=null;long gen=0L;
            boolean finalizeNow=false,stopped=false,detach=false;
            int ownerDisconnect=0;
            Peer promoted=null;
            ThemeNegEnd themeEnd=null;
            synchronized(value) {
                if(value.closing)return;
                if(event==1L)value.controllers.put(key,Boolean.TRUE);
                else if(event==2L)value.controllers.remove(key);
                value.ctlSeen=true;value.ctlEvent=event;value.ctlAt=System.nanoTime();
                if(event==2L&&!value.nativeWired&&!value.nativeFinalized) {
                    boolean matchLive=false;
                    if(value.active!=null&&present(value.active.deviceId)&&same(id,value.active.deviceId))matchLive=true;
                    else if(value.explicitConnect!=null&&present(value.explicitConnect.deviceId)&&same(id,value.explicitConnect.deviceId))matchLive=true;
                    if(matchLive) {
                        value.activeEndAttributed=true;
                        value.unattributedStatusEndGen=-1L;
                        if(value.pendingAmbiguousFinalizeGen==value.generation||value.ambiguousFinalizeGen==value.generation) {
                            boolean activeExplicitStop=value.disconnectRequested||value.stopPeer!=null||value.cancelTarget!=null;
                            ownerDisconnect=activeExplicitStop?1:0;
                            if(ownerDisconnect==1)detach=value.takeExplicitDetachLocked();
                            if(value.stopPeer!=null)stopped=true;
                            promoted=value.finishActiveWirelessLocked(true);
                            value.failedFinalizeOwed=false;
                            themeEnd=value.snapshotThemeNegEndLocked();
                            finalizeNow=true;
                        }
                    }
                }
                if(event==1L&&value.stopArmed&&value.stopReregistered&&value.stopPeer!=null&&value.stopTry<STOP_TRIES) {
                    wake=value.stopPeer;gen=value.stopGen;
                }
            }
            if(finalizeNow) {
                notifyThemeClimateAllEnded(1,ownerDisconnect,value.service,themeEnd,false);
                if(stopped) {
                    value.stopLine(5,-1);
                    synchronized(value) { value.stopClearLocked(); }
                }
                if(detach)value.post(17,null);
                value.post(0,null);
                if(promoted!=null&&!value.postFor(promoted.generation,1,promoted))value.revokePendingByPeer(promoted);
            }
            // slot then finds the tries spent (STOP_TRIES) and returns.
            if(wake!=null&&(value.worker==null||!value.worker.post(new Work(value,gen,11,wake,0))))log("worker rejected operation");
        } catch(Throwable error) { }
    }
     
    static final boolean CALL_STATE_ON=true;
    static final long CALL_DELAY_MS=500L;
    static final int CALL_TRIES=3;
    static final String CALL_STATE_METHOD="Iap2SvcTelephonyStartCallState", CALL_UPDATES_METHOD="Iap2SvcTelephonyStartUpdates";
    /** Under the owner monitor: the generation whose subscriptions are armed (-1 none) and which of the two started. */
    long callGen=-1L;
    long callEpoch;
    boolean callStateOk, callUpdatesOk, callClientArmed;
    static final Object CALL_LOCK=new Object();
    static long callSequence;
     
    public static void callIdentified(int what) {
        if(what!=0)return;
        if(!Bridge.sCpClient)return;
        if(!CALL_STATE_ON&&!NOW_PLAYING_ON)return;
        try {
            DanpungProjectionOwner value=current;if(value==null)return;
            value.rearmClientPhoneServices();
        } catch(Throwable error) { }
    }
    /** Re-arm telephony and NowPlaying subscriptions whenever comp=5 identifies on Iap2Service.mHandleIap2. */
    void rearmClientPhoneServices() {
        try {
            long gen, cEpoch=0L, nEpoch=0L;
            boolean call=false, now=false;
            synchronized(this) {
                if(closing||service==null||Bridge.sUsb||nativeFinalized||disconnectRequested||endPosted)return;
                gen=generation;
                if(CALL_STATE_ON) {
                    callGen=gen;cEpoch=++callEpoch;callStateOk=false;callUpdatesOk=false;callClientArmed=true;call=true;
                }
                if(NOW_PLAYING_ON) {
                    nowGen=gen;nEpoch=++nowEpoch;nowTitleGen=-1L;nowClientArmed=true;now=true;
                }
            }
            if(call) {
                boolean posted=worker!=null&&worker.postDelayed(new Call(this,gen,cEpoch,1),CALL_DELAY_MS);
                callLine(posted?1:6,gen,0,-1,-1);
            }
            if(now) {
                boolean posted=worker!=null&&worker.postDelayed(new Now(this,gen,nEpoch,1),NOW_DELAY_MS);
                nowLine(posted?1:6,gen,0,-1,-1);
            }
        } catch(Throwable error) { }
    }
    /** A CP session can stay on the initial component-4 attachment. Publish has confirmed a paired native
     * wireless session. Its live attachment must also match the current owner before using this second trigger. */
    boolean publishedPhoneLinkLocked(long token) {
        if(!validLocked(token)||!connectedPosted||active==null||!nativeStarted||nativeFinalized||
                disconnectRequested||endPosted||Bridge.sUsb)return false;
        return Bridge.sCpClient||(Bridge.sSession&&same(active.address,Bridge.sAddr));
    }
    void armPhoneServices(long publishedToken) {
        try {
            long gen, cEpoch=0L, nEpoch=0L;
            boolean call=false, now=false;
            synchronized(this) {
                if(closing||publishedToken>=0&&!publishedPhoneLinkLocked(publishedToken))return;
                gen=generation;
                boolean client=Bridge.sCpClient;
                if(CALL_STATE_ON&&(callGen!=gen||(client&&!callClientArmed))) {
                    callGen=gen;cEpoch=++callEpoch;callStateOk=false;callUpdatesOk=false;callClientArmed=client;call=true;
                }
                if(NOW_PLAYING_ON&&(nowGen!=gen||(client&&!nowClientArmed))) {
                    nowGen=gen;nEpoch=++nowEpoch;nowTitleGen=-1L;nowClientArmed=client;now=true;
                }
            }
            if(call) {
                boolean posted=worker!=null&&worker.postDelayed(new Call(this,gen,cEpoch,1),CALL_DELAY_MS);
                callLine(posted?1:6,gen,0,-1,-1);
            }
            if(now) {
                boolean posted=worker!=null&&worker.postDelayed(new Now(this,gen,nEpoch,1),NOW_DELAY_MS);
                nowLine(posted?1:6,gen,0,-1,-1);
            }
        } catch(Throwable error) { }
    }

    private static volatile Class<?> callHandlerIface;
    private static volatile java.lang.reflect.Method callMethodId, callMethodName, callMethodStatus, callMethodDir;

    private static java.lang.reflect.Method resolveCallMethod(Object handler, String name, Class<?>... params) throws Exception {
        Class<?> iface = callHandlerIface;
        if (iface == null) {
            try {
                iface = Class.forName("com.daudio.app.dipo.e.q");
                callHandlerIface = iface;
            } catch (Throwable ignored) { }
        }
        if (iface != null && iface.isInstance(handler)) {
            if ("a".equals(name)) {
                java.lang.reflect.Method m = callMethodId;
                if (m == null) { m = iface.getMethod("a", String.class, String.class); callMethodId = m; }
                return m;
            }
            if ("m".equals(name)) {
                java.lang.reflect.Method m = callMethodName;
                if (m == null) { m = iface.getMethod("m", String.class); callMethodName = m; }
                return m;
            }
            if ("s".equals(name)) {
                java.lang.reflect.Method m = callMethodStatus;
                if (m == null) { m = iface.getMethod("s", Integer.TYPE); callMethodStatus = m; }
                return m;
            }
            if ("aM".equals(name)) {
                java.lang.reflect.Method m = callMethodDir;
                if (m == null) { m = iface.getMethod(callDirectionMethod(), Integer.TYPE); callMethodDir = m; }
                return m;
            }
        }
        java.lang.reflect.Method m = handler.getClass().getMethod("aM".equals(name) ? callDirectionMethod() : name, params);
        m.setAccessible(true);
        return m;
    }

    private static final class CallEntry {
        // 타입은 private으로 유지하고 Java 7 대상 빌드의 생성자 접근용 합성 클래스를 피한다.
        CallEntry() { }

        String remoteId = "";
        String callerName = "";
        int status = -1;
        int direction = -1;
    }
    private static final Object CALL_STATE_LOCK = new Object();
    private static final int CALL_CACHE_MAX = 16;
    private static java.lang.ref.WeakReference<Object> callHandlerRef;
    private static final java.util.LinkedHashMap<String, CallEntry> LIVE_CALLS =
            new java.util.LinkedHashMap<String, CallEntry>();
    private static String lastCallUuid;

    static void resetCallStateCache() {
        synchronized (CALL_STATE_LOCK) {
            callHandlerRef = null;
            LIVE_CALLS.clear();
            lastCallUuid = null;
        }
    }

    /** Post-loop dispatch for stock e/d CallStateUpdate (0x1e) with per-UUID field isolation and unambiguous UUID-less rule. */
    public static void onCpCallStateNoti(Object handler, String remoteId, String callerName,
                                         int status, int direction, String uuid, int presentMask) {
        if (handler == null || presentMask == 0) return;
        String targetUuid = null;
        String sendRemoteId = "";
        String sendCallerName = "";
        int sendStatus = 0;
        int sendDir = 0;
        boolean dispatchId = false;
        boolean dispatchName = false;
        boolean dispatchStatus = false;
        boolean dispatchDir = false;
        synchronized (CALL_STATE_LOCK) {
            if (callHandlerRef == null || callHandlerRef.get() != handler) {
                callHandlerRef = new java.lang.ref.WeakReference<Object>(handler);
                LIVE_CALLS.clear();
                lastCallUuid = null;
            }
            boolean hasUuidBit = (presentMask & 0x10) != 0;
            boolean hasRemoteId = (presentMask & 0x1) != 0;
            boolean hasName = (presentMask & 0x2) != 0;
            boolean hasStatus = (presentMask & 0x4) != 0;
            boolean hasDir = (presentMask & 0x8) != 0;
            boolean isEndStatus = hasStatus && (status == 0 || status == 6);
            if (hasUuidBit) {
                if (uuid == null || uuid.length() == 0) return;
                targetUuid = uuid;
                lastCallUuid = uuid;
                CallEntry entry = LIVE_CALLS.get(uuid);
                if (entry == null) {
                    entry = new CallEntry();
                    if (!isEndStatus) {
                        while (LIVE_CALLS.size() >= CALL_CACHE_MAX) {
                            java.util.Iterator<String> it = LIVE_CALLS.keySet().iterator();
                            if (!it.hasNext()) break;
                            it.next();
                            it.remove();
                        }
                        LIVE_CALLS.put(uuid, entry);
                    }
                }
                if (hasRemoteId) entry.remoteId = remoteId != null ? remoteId : "";
                if (hasName) entry.callerName = callerName != null ? callerName : "";
                if (hasStatus) entry.status = status;
                if (hasDir) entry.direction = direction;
                sendRemoteId = entry.remoteId;
                sendCallerName = entry.callerName;
                sendStatus = status;
                sendDir = direction;
                dispatchId = true;
                dispatchName = hasName;
                dispatchStatus = hasStatus;
                dispatchDir = hasDir;
                if (isEndStatus) LIVE_CALLS.remove(uuid);
            } else {
                // UUID omitted: ignore stale parser bE; apply ONLY when one live call exists
                // AND it is the most recent explicit-UUID target (never a bystander held call).
                if (LIVE_CALLS.size() != 1 || lastCallUuid == null) return;
                CallEntry entry = LIVE_CALLS.get(lastCallUuid);
                if (entry == null) return;
                targetUuid = lastCallUuid;
                if (hasRemoteId) entry.remoteId = remoteId != null ? remoteId : "";
                if (hasName) entry.callerName = callerName != null ? callerName : "";
                if (hasStatus) entry.status = status;
                if (hasDir) entry.direction = direction;
                sendRemoteId = entry.remoteId;
                sendCallerName = entry.callerName;
                sendStatus = status;
                sendDir = direction;
                dispatchId = true;
                dispatchName = hasName;
                dispatchStatus = hasStatus;
                dispatchDir = hasDir;
                if (isEndStatus) LIVE_CALLS.remove(targetUuid);
            }
        }
        if (!dispatchId) return;
        try {
            resolveCallMethod(handler, "a", String.class, String.class).invoke(handler, sendRemoteId, targetUuid);
            if (dispatchName) {
                resolveCallMethod(handler, "m", String.class).invoke(handler, sendCallerName);
            }
            if (dispatchStatus) {
                resolveCallMethod(handler, "s", Integer.TYPE).invoke(handler, Integer.valueOf(sendStatus));
            }
            if (dispatchDir) {
                resolveCallMethod(handler, "aM", Integer.TYPE).invoke(handler, Integer.valueOf(sendDir));
            }
        } catch (Throwable ignored) { }
    }
     
    // A rejected initial subscription and a stalled accepted one have independent budgets.
    long routeRetryGeneration = -1L;

    private boolean routeLiveLocked(long token) {
        return generation == token && !closing && nativeStarted && !nativeFinalized && !nativeWired
                && !disconnectRequested && !endPosted && !Bridge.sUsb;
    }

    static final long ROUTE_PROBE_MS = 50000L, ROUTE_GRACE_MS = 10000L;
    // Same bounded Start-only policy as HMG Phone Projection TBT 0.1.93.
    // V039 also has an authoritative phone TBT owner and successful cluster receipt.
    static final long ROUTE_STOP_DELAY_MS = 250L, ROUTE_STOP_WAIT_MS = 5000L;
    static final long ROUTE_RECENT_MS = 10000L;
    private static final String LANE_ONLY_TOKEN = "danpung.lane_only";
    private static final Object NO_ACTIVE_SUBSCRIPTION = new Object();
    private long lastRecoveryGeneration=-1L,lastRecoveryMs;
    private RouteTicket subscription, requestedSubscription;

    /** Snapshot active wireless route subscription for arrival-time 0x5202 stamping; null in standalone/wired mode. */
    public static Object currentWirelessRouteStamp() {
        return currentWirelessRouteStamp(false);
    }

    public static Object currentWirelessRouteStamp(boolean unframedLeg) {
        RouteDispatch md = MANEUVER_DISPATCH.get();
        if (md != null) return maneuverStamp(md);
        DanpungProjectionOwner o = current;
        if (o == null) return null;
        synchronized (o) {
            if (o.nativeWired || Bridge.sUsb) return null;
            if (current != o || o.closing || !o.nativeStarted || o.nativeFinalized
                    || o.disconnectRequested || o.endPosted
                    || o.subscription == null || !o.subscription.liveLocked()
                    || o.subscription.ended || (unframedLeg && o.subscription.drainingOldInput)) {
                return NO_ACTIVE_SUBSCRIPTION;
            }
            return o.subscription;
        }
    }

    /** Only stamp fields actually parsed in this maneuver dispatch. */
    public static Object currentManeuverStamp() {
        RouteDispatch md = MANEUVER_DISPATCH.get();
        return md == null ? null : maneuverStamp(md);
    }

    private static Object maneuverStamp(RouteDispatch md) {
        if (!md.approved || (md.ticket != null && !dispatchStillLive(md, md.output))) return NO_ACTIVE_SUBSCRIPTION;
        DanpungProjectionOwner o = current;
        if (o == null) return NO_ACTIVE_SUBSCRIPTION;
        synchronized (o) {
            if (current != o) return NO_ACTIVE_SUBSCRIPTION;
            if (o.nativeWired || Bridge.sUsb) return md.token == null ? null : NO_ACTIVE_SUBSCRIPTION;
            RouteTicket t = o.subscription;
            return t != null && md.token == t && t.liveLocked() && !t.ended ? t : NO_ACTIVE_SUBSCRIPTION;
        }
    }

    public static boolean isRejectedRouteStamp(Object stamp) {
        return stamp == NO_ACTIVE_SUBSCRIPTION;
    }

    private static final class RouteDispatch {
        final Object output;
        final Object message;
        boolean approved, laneOnly;
        Object token, wiredToken;
        RouteTicket ticket;
        RouteDispatch(Object output, Object message) {
            this.output = output;
            this.message = message;
        }
    }
    private static final ThreadLocal<RouteDispatch> ROUTE_DISPATCH = new ThreadLocal<RouteDispatch>();
    private static final ThreadLocal<RouteDispatch> MANEUVER_DISPATCH = new ThreadLocal<RouteDispatch>();

    private Handler wiredRouteQueue;
    private Object wiredRouteOutput, wiredRouteScope;
    private Runnable wiredClearRetry;
    private Runnable revokeDestination;
    // Wired generation numbers may survive a transport switch. The queue
    // binding itself is discarded on detach, even while sUsb is still set.
    public static Object wiredDestinationScope(Object output) {
        DanpungProjectionOwner o = current;
        if (o == null) return null;
        synchronized (o) {
            return current == o && o.wiredRouteOutput == output ? o.wiredRouteScope : null;
        }
    }
    private java.lang.ref.WeakReference<RouteTicket> stoppedTicket;
    private long stoppedAt;

    private void cancelDestinationLocked() {
        Runnable revoke = revokeDestination;
        revokeDestination = null;
        if (revoke != null) revoke.run(); // volatile invalidation, never takes the CP turn lock
    }

    // Capture a phone-declared end before the stock parser clears the route.
    // Do not call the CP turn code while holding the session monitor.
    private void markDestinationEnd(RouteDispatch d, RouteTicket retiring) {
        try {
            if (retiring == null && !dispatchStillLive(d, d.output)) return;
            Object token = retiring != null ? retiring : d.ticket != null ? d.ticket : wiredDestinationScope(d.output);
            // Some phones relinquish Controller just before the terminal
            // update. NA may witness only Inactive on this exact ticket,
            // never a new route, maneuver, lane update or watchdog refresh.
            String method = "destinationEnd";
            if (retiring != null) {
                boolean observed = routeOwner(retiring.sender, retiring.binder, d.output, "NA");
                if (!observed && !routeController(retiring.sender, retiring.binder, d.output)) return;
                synchronized (this) {
                    if (!recentStopLocked(retiring) && !(observed && retiringLocked(retiring, d.output))) return;
                }
                if (observed) method = "releasedDestinationEnd";
            }
            Object mark = Class.forName("kr.danpung.DanpungCpTurn")
                    .getMethod(method, Object.class, Object.class, Object.class)
                    .invoke(null, d.output, d.message, token);
            if (!(mark instanceof Runnable)) return;
            synchronized (this) {
                if (current != this || (retiring != null
                        ? !recentStopLocked(retiring) && !retiringLocked(retiring, d.output)
                        : !dispatchStillLive(d, d.output))) {
                    ((Runnable)mark).run();
                    return;
                }
                cancelDestinationLocked();
                revokeDestination = (Runnable)mark;
            }
        } catch (Throwable ignored) { /* always preserve the OEM end */ }
    }

    private boolean retiringLocked(RouteTicket ticket, Object output) {
        return ticket.liveLocked() && requestedSubscription == ticket && ticket.output == output
                && ticket.queue != null && ticket.inputThread == Thread.currentThread()
                && ticket.written != null && !ticket.ended && ticket.stoppedMs < 0;
    }

    private boolean recentStopLocked(RouteTicket stopped) {
        long age = routeMillis() - stoppedAt;
        return current == this && stoppedTicket != null && stoppedTicket.get() == stopped
                && subscription == null && requestedSubscription == null && routeLiveLocked(stopped.generation)
                && age >= 0L && age <= 500L;
    }

    private void cancelWiredClearRetryLocked() {
        stoppedTicket = null;
        cancelDestinationLocked();
        if (wiredClearRetry != null && wiredRouteQueue != null) wiredRouteQueue.removeCallbacks(wiredClearRetry);
        wiredClearRetry = null;
        wiredRouteQueue = null;
        wiredRouteOutput = null;
        wiredRouteScope = null;
    }

    private boolean bindWiredRouteLocked(Handler queue, Object output) {
        if (!nativeWired && !Bridge.sUsb) return false;
        if (wiredRouteQueue != queue || wiredRouteOutput != output) {
            cancelWiredClearRetryLocked();
            wiredRouteQueue = queue;
            wiredRouteOutput = output;
            wiredRouteScope = new Object();
        }
        return true;
    }

    private void cancelRouteLocked() {
        cancelWiredClearRetryLocked();
        RouteTicket old = subscription;
        subscription = null; requestedSubscription = null;
        if (old != null && old.queue != null) {
            old.queue.removeCallbacks(old);
            old.cancelClearRetryLocked();
        }
        // A reentrant cancellation can run on the parsing thread too. Keep a matching
        // rejection until the post-hook consumes it, so "no dispatch" cannot approve it.
        invalidateDispatch(ROUTE_DISPATCH);
        invalidateDispatch(MANEUVER_DISPATCH);
    }

    private static void invalidateDispatch(ThreadLocal<RouteDispatch> slot) {
        RouteDispatch d = slot.get();
        if (d != null) {
            d.approved = false;
            d.ticket = null;
            d.token = null;
        }
    }

    private static final class RouteTicket implements Runnable, java.util.concurrent.Callable<Boolean> {
        final DanpungProjectionOwner owner;
        final long generation;
        Object sender, binder, output, receipt;
        String[] components;
        Handler queue;
        Thread inputThread;
        Object written;
        boolean argumentsA, argumentsB, pending, probed, ended;
        long stoppedMs=-1L;
        long inputMs, writtenMs=-1L, probedMs, acceptedUptime, pulse, probePulse, writeSeq, probeWriteSeq;
        // An old handler without a 0x5202 envelope cannot date a leg while draining pre-accept input.
        boolean drainingOldInput;
        Runnable clearRetry;
        void cancelClearRetryLocked() {
            if (clearRetry != null) {
                queue.removeCallbacks(clearRetry);
                clearRetry = null;
            }
        }
        int clearAttempts;
        RouteTicket(DanpungProjectionOwner owner) { this.owner=owner; this.generation=owner.generation; }
        // All state after publication is read/written under owner; external calls run unlocked.
        boolean liveLocked() {
            return current==owner && owner.subscription==this && owner.routeLiveLocked(generation);
        }
        boolean sameProbeLocked() {
            if (!liveLocked() || !probed || receipt != written) return false;
            if (receipt == null) return !ended && probePulse == pulse;
            return probeWriteSeq == writeSeq && (!ended || probePulse == pulse);
        }
        public Boolean call() {
            Object target;
            synchronized(owner) { if(!sameProbeLocked()) return Boolean.FALSE; target=output; }
            if(!routeController(sender,binder,target)) return Boolean.FALSE;
            synchronized(owner) { return Boolean.valueOf(sameProbeLocked() && output==target); }
        }
        void postLocked(long ms) {
            if(!pending && liveLocked() && queue!=null) pending=queue.postDelayed(this,ms);
        }
        public void run() {
            try {
                boolean followup, loss, request=false; Object target, stamp; long wSeq;
                synchronized(owner) {
                    pending=false;
                    if(!liveLocked() || Thread.currentThread()!=inputThread) return;
                    if(written==null && (ended || stoppedMs>=0)) return;
                    long now=routeMillis();
                    followup=probed;
                    loss=stoppedMs>=0;
                    if(followup && receipt==null) return;
                    long baseMs=loss?stoppedMs:(followup?probedMs:(written!=null && writtenMs>=0L?writtenMs:inputMs));
                    long age=now-baseMs;
                    long wait=ended?0L:loss?(followup?ROUTE_STOP_WAIT_MS:ROUTE_STOP_DELAY_MS)
                            :(followup?ROUTE_GRACE_MS:ROUTE_PROBE_MS);
                    if(age<0) return;
                    if(age<wait) { postLocked(wait-age); return; }
                    if(!followup) {
                        probed=true; probedMs=now; probePulse=pulse; probeWriteSeq=writeSeq; receipt=written;
                        request=(!loss || age<ROUTE_STOP_WAIT_MS) &&
                                (owner.lastRecoveryGeneration!=generation ||
                                        now-owner.lastRecoveryMs>=ROUTE_RECENT_MS);
                        if(request){owner.lastRecoveryGeneration=generation;owner.lastRecoveryMs=now;}
                    }
                    else if(clearAttempts==0) clearAttempts=1;
                    else if(clearAttempts==1) clearAttempts=2;
                    else return;
                    target=output; stamp=receipt; wSeq=writeSeq;
                }
                if(!call().booleanValue() || stamp!=routeReceipt(target)
                        || (stamp==null && !routeGuidanceAllowed())) return;
                if(!followup) {
                    boolean accepted=request && routeStart(this);
                    routeNote(generation,loss?5:4,request?(accepted?1:0):-1);
                    if(stamp!=null) {
                        synchronized(owner) {
                            if(sameProbeLocked() && writeSeq==wSeq) postLocked(loss?
                                    Math.max(0L,ROUTE_STOP_WAIT_MS-(routeMillis()-stoppedMs)):ROUTE_GRACE_MS);
                        }
                    }
                    return;
                }
                // Silence alone may be expected in a tunnel. Keep the ordinary
                // subscription probe. Only defer its final sweep while this
                // exact successful receipt is being advanced by vehicle speed.
                // Never defer an explicit end or a stopped subscription.
                boolean keep=false;
                if(!loss && stamp!=null) {
                    try {
                        keep=Boolean.TRUE.equals(Class.forName("kr.danpung.DanpungCpTurn")
                                .getMethod("tunnelHolding",Object.class,Object.class)
                                .invoke(null,target,stamp));
                    } catch(Throwable unavailable) { }
                }
                if(keep) {
                    synchronized(owner) {
                        if(!ended && stoppedMs<0 && sameProbeLocked() && writeSeq==wSeq) {
                            clearAttempts=0;
                            postLocked(1000L);
                            return;
                        }
                    }
                }
                Object expired=Class.forName("kr.danpung.DanpungCpTurn")
                        .getMethod("expireRoute",Object.class,Object.class,java.util.concurrent.Callable.class)
                        .invoke(null,target,stamp,this);
                synchronized(owner) {
                    if(Boolean.FALSE.equals(expired) && clearAttempts<2 && sameProbeLocked() && writeSeq==wSeq)
                        postLocked(1000L);
                }
            } catch(Throwable unavailable) { }
        }
    }

    static long routeMillis() { return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(monoNs()); }

    private static boolean routeController(Object sender, Object binder, Object output) {
        return routeOwner(sender, binder, output, "Controller");
    }

    private static boolean routeOwner(Object sender, Object binder, Object output, String expected) {
        try {
            Class<?> type=sender.getClass();
            Object mode=read(type,"ar",sender);
            if (!(mode instanceof Enum) || !expected.equals(((Enum<?>)mode).name()) ||
                    read(type,"ah",sender) != output) return false;
            return binder != null && binder == read(type,"ac",sender);
        } catch (Throwable error) { return false; }
    }
    static Object routeReceipt(Object output) throws Exception {
        return Class.forName("kr.danpung.DanpungCpTurn").getMethod("routeReceipt",Object.class).invoke(null,output);
    }
    private static boolean routeGuidanceAllowed() throws Exception {
        return Boolean.TRUE.equals(Class.forName("kr.danpung.DanpungCpTurn")
                .getMethod("guidanceAllowed").invoke(null));
    }
    private static boolean routeStart(RouteTicket ticket) {
        try {
            java.lang.reflect.Method start=Class.forName("com.tcc.iap2.IIap2Service")
                    .getMethod("Iap2SvcStartRouteGuidanceUpdate",String[].class,Boolean.TYPE,Boolean.TYPE);
            Object expected=ticket.receipt;
            if (!ticket.call().booleanValue() || routeReceipt(ticket.output)!=expected
                    || (expected==null && !routeGuidanceAllowed())
                    || !ticket.call().booleanValue()) return false;
            return Boolean.TRUE.equals(start.invoke(ticket.binder, ticket.components.clone(),
                    Boolean.valueOf(ticket.argumentsA), Boolean.valueOf(ticket.argumentsB)));
        } catch (Throwable error) { return false; }
    }
    /** Capture the live session/subscription token before buffering a pending 0x5201 route. */
    public static Object routeToken(Object output) {
        if (output == null) return null;
        DanpungProjectionOwner o = current;
        if (o == null) return null;
        RouteTicket t;
        Object sender = null, binder = null;
        long gen;
        synchronized (o) {
            if (current != o || o.closing || !(o.nativeStarted || o.nativeWired || Bridge.sUsb) || o.nativeFinalized
                    || o.disconnectRequested || o.endPosted) return null;
            t = o.subscription;
            gen = o.generation;
            if (t != null) {
                if (!t.liveLocked() || t.ended || (t.output != null && t.output != output))
                    return null;
                sender = t.sender;
                binder = t.binder;
            } else if (!o.nativeWired && !Bridge.sUsb) {
                return null;
            }
        }
        if (t != null) {
            if (sender != null && binder != null && !routeController(sender, binder, output))
                return null;
            return t;
        }
        return Long.valueOf(gen);
    }
    /** Re-verify that a previously captured route token still belongs to the active session/owner. */
    public static boolean routeTokenValid(Object output, Object token) {
        if (output == null || token == null) return false;
        if (token instanceof RouteTicket) {
            RouteTicket t = (RouteTicket) token;
            Object sender, binder;
            synchronized (t.owner) {
                if (!t.liveLocked() || t.ended || (t.output != null && t.output != output))
                    return false;
                sender = t.sender;
                binder = t.binder;
            }
            if (sender != null && binder != null && !routeController(sender, binder, output))
                return false;
            synchronized (t.owner) {
                return t.liveLocked() && !t.ended && (t.output == null || t.output == output);
            }
        }
        if (token instanceof Long) {
            long gen = ((Long) token).longValue();
            DanpungProjectionOwner o = current;
            if (o == null) return false;
            synchronized (o) {
                return current == o && o.generation == gen && !o.closing && (o.nativeStarted || o.nativeWired || Bridge.sUsb)
                        && !o.nativeFinalized && !o.disconnectRequested && !o.endPosted;
            }
        }
        return false;
    }
    /** Request a fresh route snapshot on the active subscription after a stale pre-render detail arrives. */
    public static boolean routeRefresh(Object output) {
        try {
            DanpungProjectionOwner o = current;
            if (o == null || output == null) return false;
            RouteTicket t;
            Object sender, binder;
            String[] comps;
            boolean argA, argB;
            long gen;
            synchronized (o) {
                t = o.subscription;
                if (t == null || !t.liveLocked() || t.ended || t.stoppedMs >= 0
                        || t.output != output || t.inputThread != Thread.currentThread()) return false;
                long now = routeMillis();
                if (o.lastRecoveryGeneration == t.generation && now - o.lastRecoveryMs < ROUTE_RECENT_MS)
                    return false;
                sender = t.sender;
                binder = t.binder;
                comps = t.components;
                argA = t.argumentsA;
                argB = t.argumentsB;
                gen = t.generation;
            }
            if (sender == null || binder == null || comps == null || comps.length == 0) return false;
            if (!routeController(sender, binder, output) || !routeGuidanceAllowed()) return false;
            synchronized (o) {
                if (current != o || o.subscription != t || !t.liveLocked() || t.ended || t.stoppedMs >= 0
                        || t.output != output || t.sender != sender || t.binder != binder) return false;
                long now = routeMillis();
                if (o.lastRecoveryGeneration == gen && now - o.lastRecoveryMs < ROUTE_RECENT_MS)
                    return false;
                o.lastRecoveryGeneration = gen;
                o.lastRecoveryMs = now;
            }
            java.lang.reflect.Method start = Class.forName("com.tcc.iap2.IIap2Service")
                    .getMethod("Iap2SvcStartRouteGuidanceUpdate", String[].class, Boolean.TYPE, Boolean.TYPE);
            boolean accepted = Boolean.TRUE.equals(start.invoke(binder, comps.clone(),
                    Boolean.valueOf(argA), Boolean.valueOf(argB)));
            routeNote(gen, 4, accepted ? 1 : 0);
            return accepted;
        } catch (Throwable error) { return false; }
    }
    public static Object routeRequest(Object sender,Object binder,String[] components,boolean a,boolean b) {
        RouteTicket ticket=(RouteTicket)routeRequest();
        if(ticket==null || sender==null || binder==null || components==null || components.length==0) return ticket;
        ticket.sender=sender; ticket.binder=binder; ticket.components=components.clone();
        ticket.argumentsA=a; ticket.argumentsB=b;
        synchronized(ticket.owner) {
            if(!ticket.owner.routeLiveLocked(ticket.generation)) return null;
            ticket.owner.cancelRouteLocked(); ticket.owner.requestedSubscription=ticket;
        }
        return ticket;
    }
    public static void routeStopped(Object sender) {
        DanpungProjectionOwner o=current;
        if(o!=null) synchronized(o) {
            if(o.requestedSubscription!=null && o.requestedSubscription.sender==sender) {
                RouteTicket t = o.subscription;
                boolean tail = t != null && t == o.requestedSubscription && t.written != null
                        && t.queue != null && t.liveLocked();
                Runnable prior = o.revokeDestination;
                if (tail) o.revokeDestination = null;
                o.cancelRouteLocked();
                if (tail) {
                    o.revokeDestination = prior;
                    // The retired ticket is deliberately weak on both sides.
                    // Keep it reachable only for this short late packet window.
                    // Its run() sees a dead subscription and cannot resubscribe.
                    try {
                        if (t.queue.postDelayed(t, 501L)) {
                            o.stoppedTicket = new java.lang.ref.WeakReference<RouteTicket>(t);
                            o.stoppedAt = routeMillis();
                        }
                    } catch (RuntimeException unavailable) { /* no late observation */ }
                }
            }
        }
    }
    /** Captured before the OEM Stop IPC. A delayed completion may not disarm a newer Start. */
    public static Object routeStopToken(Object sender,Object binder,String[] components) {
        DanpungProjectionOwner o=current;
        if(o==null)return null;
        synchronized(o){
            RouteTicket t=o.requestedSubscription;
            return t!=null && t.sender==sender && t.binder==binder &&
                    java.util.Arrays.equals(t.components,components)?t:null;
        }
    }
    /** True suppresses only this Stop's following nS()/sendHudBlank. An actual
     * mode/route end always falls through; the original Stop IPC is preserved. */
    public static boolean routeStopResult(Object token,boolean accepted) {
        if(!(token instanceof RouteTicket))return false;
        RouteTicket t=(RouteTicket)token;
        DanpungProjectionOwner o=t.owner;
        try {
            Object target,stamp;
            synchronized(o){
                if(current!=o || o.generation!=t.generation || o.requestedSubscription!=t)return true;
                if(!accepted || !t.liveLocked() || t.ended || t.queue==null || t.written==null)return false;
                target=t.output;stamp=t.written;
            }
            if(!routeController(t.sender,t.binder,target) || routeReceipt(target)!=stamp)return false;
            synchronized(o){
                if(!t.liveLocked() || t.ended || t.output!=target || t.written!=stamp)return false;
                if(t.stoppedMs>=0)return t.pending || t.probed;
                long now=routeMillis();
                if(now<t.inputMs || now-t.inputMs>ROUTE_RECENT_MS)return false;
                if(t.pending)t.queue.removeCallbacks(t);
                t.pending=false;t.probed=false;t.stoppedMs=now;t.clearAttempts=0;
                t.postLocked(ROUTE_STOP_DELAY_MS);
                return t.pending;
            }
        } catch(Throwable ignored){return false;}
    }
    /** Return the raw 0x5201 message currently being dispatched on this thread for output, or null. */
    public static Object routeDispatchMessage(Object output) {
        if (output == null) return null;
        RouteDispatch d = ROUTE_DISPATCH.get();
        if (d != null && d.output == output) return d.message;
        return null;
    }
    private static boolean dispatchStillLive(RouteDispatch d, Object output) {
        if (d == null || !d.approved) return false;
        Object target = output == null ? d.output : output;
        RouteTicket t = d.ticket;
        if (t == null) {
            if (d.wiredToken != null) return routeTokenValid(target, d.wiredToken);
            return d.token == null || routeTokenValid(target, d.token);
        }
        DanpungProjectionOwner o = t.owner;
        synchronized (o) {
            return current == o && o.subscription == t
                    && (o.requestedSubscription == null || o.requestedSubscription == t) && t.liveLocked()
                    && (t.output == null || target == null || t.output == target)
                    && (!t.ended || (d.token == null && !d.laneOnly));
        }
    }

    /** Return per-message approval token from routeInput, Boolean.FALSE if explicitly rejected, or live routeToken fallback. */
    public static Object routeMessageToken(Object output, Object message) {
        if (output == null) return null;
        RouteDispatch d = ROUTE_DISPATCH.get();
        if (d != null && d.output == output && (message == null || d.message == message)) {
            if (!dispatchStillLive(d, output)) return Boolean.FALSE;
            return d.laneOnly ? LANE_ONLY_TOKEN : d.token;
        }
        return routeToken(output);
    }
    /** A valid route end is approved even though its route token is null. */
    public static boolean routeApproved(Object output, Object message) {
        RouteDispatch d = ROUTE_DISPATCH.get();
        if (d != null && (output == null || d.output == output) && (message == null || d.message == message)) {
            return dispatchStillLive(d, output);
        }
        return true;
    }

    /** Packet kind stays fixed until the handler finishes, including after ticket cancellation. */
    public static boolean isLaneOnlyDispatch() {
        RouteDispatch d = ROUTE_DISPATCH.get();
        return d != null && d.laneOnly;
    }

    public static boolean isRejectedRouteDispatch(Object output, Object message) {
        RouteDispatch d = ROUTE_DISPATCH.get();
        return d != null && (output == null || d.output == output) && (message == null || d.message == message)
                && !dispatchStillLive(d, output);
    }

    /** Clear thread-local routeInput outcome after routeUpdated completes. */
    public static void clearRouteMessageToken(Object output, Object message) {
        if (output == null && message == null) {
            ROUTE_DISPATCH.remove();
            return;
        }
        RouteDispatch d = ROUTE_DISPATCH.get();
        if (d != null && d.output == output && (message == null || d.message == message)) {
            ROUTE_DISPATCH.remove();
        }
    }
    /** Invoked on the OEM 0x5202 Handler with the raw android.os.Message envelope before beforeManeuver/u.d. */
    public static void maneuverInput(Handler queue, Object output, Object message, android.os.Message event) {
        ROUTE_DISPATCH.remove();
        try {
            DanpungProjectionOwner o = current;
            if (o == null || queue == null || output == null || message == null || event == null) {
                MANEUVER_DISPATCH.remove();
                return;
            }
            boolean wired;
            synchronized (o) { wired = o.bindWiredRouteLocked(queue, output); }
            if (wired) {
                RouteDispatch md = new RouteDispatch(output, message);
                md.approved = true;
                md.token = null;
                MANEUVER_DISPATCH.set(md);
                return;
            }
            RouteDispatch md = new RouteDispatch(output, message);
            MANEUVER_DISPATCH.set(md);
            RouteTicket t;
            Object sender, binder;
            synchronized (o) {
                t = o.subscription;
                if (t == null || !t.liveLocked() || t.ended || t.acceptedUptime <= 0L
                        || event.getWhen() <= t.acceptedUptime) return;
                if (t.queue != null && (t.queue != queue || t.output != output
                        || t.inputThread != Thread.currentThread())) return;
                sender = t.sender;
                binder = t.binder;
            }
            if (!routeController(sender, binder, output)) return;
            synchronized (o) {
                if (!t.liveLocked() || t.ended || (t.queue != null && (t.queue != queue
                        || t.output != output || t.inputThread != Thread.currentThread()))) return;
                md.approved = true;
                md.ticket = t;
                md.token = t;
            }
        } catch (Throwable ignored) { }
    }
    /** True unless maneuverInput explicitly rejected this 0x5202 envelope on the current thread. */
    public static boolean maneuverApproved(Object output, Object message) {
        RouteDispatch md = MANEUVER_DISPATCH.get();
        if (md != null && (output == null || md.output == output)
                && (message == null || md.message == message)) {
            return maneuverStamp(md) != NO_ACTIVE_SUBSCRIPTION;
        }
        return true;
    }
    /** Clear thread-local maneuverInput outcome after afterManeuver completes. */
    public static void clearManeuverMessageToken(Object output, Object message) {
        RouteDispatch md = MANEUVER_DISPATCH.get();
        if (md != null && (output == null || md.output == output)
                && (message == null || md.message == message)) {
            MANEUVER_DISPATCH.remove();
        }
    }
    private static final class ClearRetry implements Runnable, java.util.concurrent.Callable<Boolean> {
        final DanpungProjectionOwner owner;
        final RouteTicket ticket;
        final long generation;
        final Handler queue;
        final Object output, wiredScope;

        ClearRetry(DanpungProjectionOwner o, RouteTicket t, Object target) {
            owner = o;
            ticket = t;
            generation = o.generation;
            queue = t == null ? o.wiredRouteQueue : t.queue;
            wiredScope = o.wiredRouteScope;
            output = target;
        }

        boolean liveLocked() {
            if (current != owner || owner.generation != generation || owner.subscription != ticket) return false;
            if (ticket != null) {
                return (owner.requestedSubscription == null || owner.requestedSubscription == ticket)
                        && ticket.liveLocked() && !ticket.ended && ticket.stoppedMs < 0L
                        && ticket.output == output && ticket.queue == queue;
            }
            return (owner.nativeWired || Bridge.sUsb) && !owner.closing && !owner.nativeFinalized
                    && !owner.disconnectRequested && !owner.endPosted && owner.wiredRouteOutput == output
                    && owner.wiredRouteQueue == queue && owner.wiredRouteScope == wiredScope;
        }

        public Boolean call() {
            synchronized (owner) { return Boolean.valueOf(liveLocked()); }
        }

        boolean dequeueLocked() {
            if (ticket == null) {
                if (owner.wiredClearRetry != this) return false;
                owner.wiredClearRetry = null;
            } else {
                if (ticket.clearRetry != this) return false;
                ticket.clearRetry = null;
            }
            return true;
        }

        public void run() {
            try {
                Class<?> turn = Class.forName("kr.danpung.DanpungCpTurn");
                synchronized (turn) {
                    synchronized (owner) {
                        if (!dequeueLocked() || !liveLocked()) return;
                    }
                    turn.getMethod("retryPendingClear", Object.class, java.util.concurrent.Callable.class)
                            .invoke(null, output, this);
                }
            } catch (Exception unavailable) {
                synchronized (owner) { dequeueLocked(); }
            }
        }
    }

    /** Bind a confirmed Arrived write to this exact OEM route queue, including wired sessions. */
    public static Object scheduleArrival(Object output, Object task) {
        DanpungProjectionOwner o = current;
        RouteDispatch dispatch = ROUTE_DISPATCH.get();
        if (o == null || output == null || !(task instanceof Runnable) || dispatch == null
                || dispatch.output != output || dispatch.laneOnly || dispatch.token == null
                || !dispatchStillLive(dispatch, output)) return null;
        synchronized (o) {
            ClearRetry guard = new ClearRetry(o, dispatch.ticket, output);
            if (guard.queue == null || !guard.liveLocked()
                    || !guard.queue.postDelayed((Runnable)task, 3000L)) return null;
            return guard;
        }
    }

    public static boolean scheduleClearRetry(final Object output, long delayMs) {
        DanpungProjectionOwner o = current;
        if (o == null || output == null) return false;
        synchronized (o) {
            RouteTicket t = o.subscription;
            ClearRetry retry = new ClearRetry(o, t, output);
            if (retry.queue == null || !retry.liveLocked()) return false;
            if ((t == null ? o.wiredClearRetry : t.clearRetry) != null) return true;
            if (!retry.queue.postDelayed(retry, Math.max(0L, delayMs))) return false;
            if (t == null) o.wiredClearRetry = retry;
            else t.clearRetry = retry;
            return true;
        }
    }

    private static int routeSignal(Object output, Object message) throws Exception {
        return ((Integer) Class.forName("kr.danpung.DanpungCpTurn")
                .getMethod("routeSignal", Object.class, Object.class).invoke(null, output, message)).intValue();
    }

    private static boolean laneOnlyRouteSignal(Object output, Object message) {
        try {
            return Boolean.TRUE.equals(Class.forName("kr.danpung.DanpungCpTurn")
                    .getMethod("isLaneOnlyRouteSignal", Object.class, Object.class).invoke(null, output, message));
        } catch (Exception unavailable) { return false; }
    }

    private static boolean routeKeepalive(Object output, Object message) {
        try {
            return Boolean.TRUE.equals(Class.forName("kr.danpung.DanpungCpTurn")
                    .getMethod("routeKeepalive", Object.class, Object.class).invoke(null, output, message));
        } catch (Throwable ignored) { return false; }
    }
    /** Invoked on the OEM 0x5201 Handler, independently of logging and 0x5202 details. */
    public static void routeInput(Handler queue,Object output,Object message,android.os.Message event) {
        MANEUVER_DISPATCH.remove();
        try {
            DanpungProjectionOwner o=current;
            if(o==null || queue==null || output==null || message==null || event==null) {
                ROUTE_DISPATCH.remove();
                return;
            }
            boolean wired;
            synchronized(o) { wired=o.bindWiredRouteLocked(queue, output); }
            if(wired) {
                RouteDispatch wd = new RouteDispatch(output, message);
                ROUTE_DISPATCH.set(wd);
                Object wiredToken = routeToken(output);
                if (wiredToken == null) return;
                int signal = routeSignal(output, message);
                if (signal >= 0) {
                    wd.wiredToken = wiredToken;
                    wd.token = signal == 0 ? null : wiredToken;
                    wd.approved = true;
                    if (signal == 0) o.markDestinationEnd(wd, null);
                    else synchronized (o) {
                        if (dispatchStillLive(wd, output)) o.cancelDestinationLocked();
                    }
                } else if (laneOnlyRouteSignal(output, message)) {
                    wd.wiredToken = wiredToken;
                    wd.token = LANE_ONLY_TOKEN;
                    wd.laneOnly = true;
                    wd.approved = true;
                }
                return;
            }
            RouteDispatch dispatch=new RouteDispatch(output,message);
            ROUTE_DISPATCH.set(dispatch);
            RouteTicket t, stopped;
            synchronized(o) {
                t=o.subscription;
                stopped = o.stoppedTicket == null ? null : o.stoppedTicket.get();
                if (t == null) {
                    // A final Inactive may trail DISABLE, Stop and sendHudBlank.
                    // Observe only on that exact queue. Never approve this input,
                    // restore the subscription, refresh a watchdog or call OEM.
                    if (stopped == null || !o.recentStopLocked(stopped) || stopped.output != output
                            || stopped.queue != queue || stopped.inputThread != Thread.currentThread()
                            || event.getWhen() <= stopped.acceptedUptime) return;
                } else if(!t.liveLocked() || t.acceptedUptime<=0L) return;
            }
            if (t == null) {
                o.markDestinationEnd(dispatch, stopped);
                return;
            }
            if (!routeController(t.sender, t.binder, output)) {
                // The release callback and the final 0x5201 can race on
                // distinct loopers. Observe both orderings without approving
                // input on the no-longer-owned projection.
                synchronized (o) {
                    if (!o.retiringLocked(t, output) || t.queue != queue
                            || event.getWhen() <= t.acceptedUptime) return;
                }
                o.markDestinationEnd(dispatch, t);
                return;
            }
            if (event.getWhen() <= t.acceptedUptime) {
                synchronized (o) {
                    if (t.liveLocked() && (t.queue == null || (t.queue == queue && t.output == output
                            && t.inputThread == Thread.currentThread()))) t.drainingOldInput = true;
                }
                return;
            }
            int signal = routeSignal(output, message);
            if (signal < 0) {
                if (laneOnlyRouteSignal(output, message)) {
                    synchronized (o) {
                        if (current == o && o.subscription == t && (o.requestedSubscription == null || o.requestedSubscription == t)
                                && t.liveLocked() && !t.ended && (t.queue == null || (t.queue == queue
                                && t.output == output && t.inputThread == Thread.currentThread()))) {
                            dispatch.ticket = t;
                            dispatch.token = LANE_ONLY_TOKEN;
                            dispatch.laneOnly = true;
                            dispatch.approved = true;
                        }
                    }
                }
                return;
            }
            boolean keepalive = signal != 0 && routeKeepalive(output, message);
            synchronized(o) {
                if(!t.liveLocked() || (t.queue!=null && (t.queue!=queue || t.output!=output ||
                        t.inputThread!=Thread.currentThread()))) return;
                if(t.ended && signal!=2)return;
                t.drainingOldInput = false;
                boolean wasEnded = t.ended;
                if (signal != 0) o.cancelDestinationLocked();
                t.ended=signal==0;t.stoppedMs=-1L;
                t.queue=queue; t.inputThread=Thread.currentThread(); t.output=output; t.inputMs=routeMillis();
                t.pulse++;
                dispatch.ticket=t;
                dispatch.approved=true;
                dispatch.token=t.ended?null:t;
                if(t.ended){
                    t.cancelClearRetryLocked();
                    // A phone end is never a transport loss. After OEM parsing has
                    // run, clean only still-owned outputs if no nS blank followed.
                    if(t.pending){t.queue.removeCallbacks(t);t.pending=false;}
                    t.probed=true;t.probePulse=t.pulse;t.probeWriteSeq=t.writeSeq;t.probedMs=t.inputMs;t.receipt=t.written;
                    t.clearAttempts=0;
                    if(t.written!=null)t.postLocked(0L);
                } else if (t.written == null || wasEnded || keepalive) {
                    if (t.written != null && keepalive) {
                        t.writtenMs = t.inputMs;
                        t.writeSeq++;
                    }
                    t.probed=false; t.receipt=null; t.clearAttempts=0;
                    t.postLocked(ROUTE_PROBE_MS);
                } else if (!t.pending) {
                    long ref = t.probed ? t.probedMs : (t.writtenMs >= 0L ? t.writtenMs : t.inputMs);
                    long wait = t.probed ? ROUTE_GRACE_MS : ROUTE_PROBE_MS;
                    long elapsed = t.inputMs - ref;
                    long delay = elapsed < 0L ? wait : Math.max(0L, wait - elapsed);
                    t.postLocked(delay);
                }
            }
            if (signal == 0) o.markDestinationEnd(dispatch, null);
        } catch(Throwable ignored) { }
    }
    /** Bind a successful OEM write to the real route handler and its captured subscription. */
    public static void routeWritten(Object output) {
        try {
            DanpungProjectionOwner o=current; if(o==null) return;
            RouteDispatch d = ROUTE_DISPATCH.get();
            if (d != null && d.output == output && (d.laneOnly || !dispatchStillLive(d, output))) return;
            boolean fromSnapshot = d != null && d.output == output;
            RouteTicket t; long seq;
            synchronized(o) {
                t=o.subscription;
                if(t==null || !t.liveLocked() || t.ended || t.output!=output || t.inputThread!=Thread.currentThread()) return;
                if (fromSnapshot && d.ticket != t) return;
                seq=t.pulse;
            }
            Object stamp=routeReceipt(output);
            synchronized(o) {
                if(!t.liveLocked() || t.pulse!=seq || stamp==null) return;
                t.written=stamp;
                // A detail-only rewrite is not a response to a route snapshot request.
                if(!fromSnapshot && t.probed && t.receipt!=null && t.pending) {
                    t.receipt=stamp;
                } else {
                    t.writtenMs=routeMillis();
                    t.writeSeq++;
                    t.probed=false;
                    t.receipt=null;
                    t.clearAttempts=0;
                    t.postLocked(ROUTE_PROBE_MS);
                }
            }
        } catch(Throwable ignored) { }
    }

    public static Object routeRequest() {
        DanpungProjectionOwner owner = current;
        if (owner == null) return null;
        synchronized (owner) {
            if (current != owner || !owner.routeLiveLocked(owner.generation)) return null;
            routeNote(owner.generation, 1, -1);
            return new RouteTicket(owner);
        }
    }

    public static boolean routeReply(Object token, boolean accepted, boolean retried) {
        if (!(token instanceof RouteTicket)) return false;
        RouteTicket ticket = (RouteTicket) token;
        DanpungProjectionOwner owner = ticket.owner;
        long gen = ticket.generation;
        synchronized (owner) {
            if (current != owner || !owner.routeLiveLocked(gen)) return false;
            if (ticket.sender!=null && owner.requestedSubscription!=ticket) return false;
            routeNote(gen, retried ? 3 : 2, accepted ? 1 : 0);
            if (accepted && ticket.sender != null && owner.subscription != ticket) {
                ticket.acceptedUptime=android.os.SystemClock.uptimeMillis(); owner.subscription=ticket;
            }
            if (accepted || retried || owner.routeRetryGeneration == gen) return false;
            owner.routeRetryGeneration = gen;
            return true;
        }
    }

    private static void routeNote(long gen, int op, int result) {
        try {
            Log.i(TAG, "routesub v=1 gen=" + clamp(gen, 0L, 99999999L) + " op=" + op + " ok=" + result);
        } catch (RuntimeException unavailable) { }
    }

    static final class Call implements Runnable {
        final DanpungProjectionOwner owner;final long gen;final long epoch;final int attempt;
        Call(DanpungProjectionOwner owner,long gen,long epoch,int attempt) {
            this.owner=owner;this.gen=gen;this.epoch=epoch;this.attempt=attempt;
        }
        public void run() { owner.callTry(gen,epoch,attempt); }
    }
    boolean callCurrentLocked(long gen,long epoch) { return !closing&&generation==gen&&callGen==gen&&callEpoch==epoch; }
    /** One try on the bridge's handler. The Binder calls run outside our monitor. */
    void callTry(long gen,long epoch,int attempt) {
        try {
            boolean haveState=true,haveUpdates=true;
            synchronized(this) {
                if(callCurrentLocked(gen,epoch)&&phoneLinkLocked(gen)) {
                    haveState=callStateOk;haveUpdates=callUpdatesOk;
                }
            }
            if(haveState&&haveUpdates) { callLine(5,gen,attempt,-1,-1);return; }
            Object service=iap2();
            int cs=haveState?1:subscribe(service,CALL_STATE_METHOD);
            int cu=haveUpdates?1:subscribe(service,CALL_UPDATES_METHOD);
            boolean live,done;
            synchronized(this) {
                live=callCurrentLocked(gen,epoch);
                if(live) { if(cs==1)callStateOk=true;if(cu==1)callUpdatesOk=true; }
                done=callStateOk&&callUpdatesOk;
            }
            if(!live) { callLine(5,gen,attempt,cs,cu);return; }
            if(done) { callLine(3,gen,attempt,cs,cu);return; }
            if(attempt>=CALL_TRIES) { callLine(4,gen,attempt,cs,cu);return; }
            if(worker!=null&&worker.postDelayed(new Call(this,gen,epoch,attempt+1),CALL_DELAY_MS))callLine(2,gen,attempt,cs,cu);
            else callLine(6,gen,attempt,cs,cu);
        } catch(Throwable error) { }
    }
    /** Bridge.sIap2, the iAP2 service DiPO bound (Bridge.onIap2Bound); null before that. */
    static Object iap2() {
        try {
            java.lang.reflect.Field field=Bridge.class.getDeclaredField("sIap2");
            field.setAccessible(true);
            return field.get(null);
        } catch(Throwable error) { return null; }
    }
    /** 1 started, 0 the service answered false, 2 the call failed, 3 no iAP2 service. Looked up on the interface. */
    static int subscribe(Object service,String name) {
        if(service==null)return 3;
        try {
            Object result=Class.forName("com.tcc.iap2.IIap2Service").getMethod(name).invoke(service);
            if(Boolean.TRUE.equals(result))return 1;
            return 0;
        } catch(Throwable error) { return 2; }
    }
    static int nextCallSequence() {
        synchronized(CALL_LOCK) {
            callSequence=callSequence<1L||callSequence>=99999999L?1L:callSequence+1L;
            return (int)callSequence;
        }
    }
    /** callsub v=1: numbers only, while logging is on. op 1 armed, 2 something left (next try posted), 3 both started,
     * 4 gave up after CALL_TRIES, 5 stale try dropped, 6 the handler refused the post. cs/cu: see subscribe(), -1 not tried. */
    void callLine(int op,long gen,int attempt,int cs,int cu) {
        if(!logOn())return;
        try {
            Log.i(TAG,"callsub v=1 seq="+nextCallSequence()+" op="+op+" gen="+clamp(gen,0L,99999999L)+" try="+attempt
                    +" cs="+cs+" cu="+cu);
        } catch(Throwable error) { }
    }
     
    static final boolean NOW_PLAYING_ON=true;
    static final long NOW_DELAY_MS=500L;
    static final int NOW_TRIES=3;
    static final String NOW_PLAYING_METHOD="Iap2SvcNowPlayingStart";
    /** Under the owner monitor: the generation whose NowPlaying start is armed (-1 none). */
    long nowGen=-1L;
    long nowEpoch;
    long nowTitleGen=-1L;
    boolean nowClientArmed;
    static final class Now implements Runnable {
        final DanpungProjectionOwner owner;final long gen;final long epoch;final int attempt;
        Now(DanpungProjectionOwner owner,long gen,long epoch,int attempt) {
            this.owner=owner;this.gen=gen;this.epoch=epoch;this.attempt=attempt;
        }
        public void run() { owner.nowTry(gen,epoch,attempt); }
    }
    boolean nowCurrentLocked(long gen,long epoch) { return !closing&&generation==gen&&nowGen==gen&&nowEpoch==epoch; }
    boolean phoneLinkLocked(long gen) {
        return !Bridge.sUsb&&!nativeFinalized&&!disconnectRequested&&(Bridge.sCpClient||publishedPhoneLinkLocked(gen));
    }
    /** One try on the bridge's handler. The Binder call runs outside our monitor. */
    void nowTry(long gen,long epoch,int attempt) {
        try {
            boolean want;
            synchronized(this) {
                want=nowCurrentLocked(gen,epoch)&&phoneLinkLocked(gen);
                if(want&&nowTitleGen==gen) { nowLine(7,gen,attempt,-1,-1);return; }
            }
            if(!want) { nowLine(5,gen,attempt,-1,-1);return; }
            int fin=carPlayFinishedFlag();
            int np=fin==1?4:subscribe(iap2(),NOW_PLAYING_METHOD);
            boolean live;
            synchronized(this) { live=nowCurrentLocked(gen,epoch); }
            if(!live) { nowLine(5,gen,attempt,np,fin);return; }
            if(np==1) {
                nowLine(3,gen,attempt,np,fin);
                // Binder success confirms a start request, not receipt of phone metadata.
                // A quiet session gets at most two more starts, each gated by owner and title.
                if(attempt<NOW_TRIES && worker!=null)
                    worker.postDelayed(new Now(this,gen,epoch,attempt+1),attempt==1?5000L:12000L);
                return;
            }
            if(attempt>=NOW_TRIES) { nowLine(4,gen,attempt,np,fin);return; }
            // A component-4 session can publish before the iAP2 media service is ready. Keep the first .5 s
            // attempt, then retry at 3 s and 12 s, bounded to the same live peer/generation.
            long delay=Bridge.sCpClient?NOW_DELAY_MS:(attempt==1?2500L:9000L);
            if(worker!=null&&worker.postDelayed(new Now(this,gen,epoch,attempt+1),delay))nowLine(2,gen,attempt,np,fin);
            else nowLine(6,gen,attempt,np,fin);
        } catch(Throwable error) { }
    }
    /** Stock DipoService field jo (isCarPlayFinished, what gl() returns) of the live service (static field at), by name:
     * 1 set, 0 clear, -1 unreadable. A field read without the jn lock: a stale value only costs one more try. */
    static int carPlayFinishedFlag() {
        try {
            Class<?> type=Class.forName("com.daudio.app.dipo.service.DipoService");
            Object service=read(type,"at",null);
            if(service==null)return -1;
            return flag(read(type,"jo",service));
        } catch(Throwable error) { return -1; }
    }
    /** nowsub v=1: numbers only, while logging is on; one seq with callsub, callkey and callstock. op as callsub (1 armed,
     * 2 next try posted, 3 started, 4 gave up after NOW_TRIES, 5 stale try dropped, 6 the handler refused the post).
     * np: as subscribe() (1 started, 0 the server answered false, 2 the call failed, 3 no iAP2 service), 4 not asked
     * because DiPO's CarPlay-finished flag was set, -1 not tried. fin: that flag at the try, 1 set, 0 clear, -1 unread
     * or not tried. */
    void nowLine(int op,long gen,int attempt,int np,int fin) {
        if(!logOn())return;
        try {
            Log.i(TAG,"nowsub v=1 seq="+nextCallSequence()+" op="+op+" gen="+clamp(gen,0L,99999999L)+" try="+attempt
                    +" np="+np+" fin="+fin);
        } catch(Throwable error) { }
    }
     
    static final boolean CALL_KEY_ON=false;
    static final String DIPO_ACTIVITY="com.daudio.app.dipo.ui.DipoActivity";
    /** Stock DipoService.Z(I)'s flags: NEW_TASK | SINGLE_TOP | CLEAR_TOP. */
    static final int DIPO_ACTIVITY_FLAGS=0x34000000;
    static final int CARPLAY_MODE_PHONE=2;
    /** DiPO screen value of the CarPlay controller screen (stock "screen is not controller" compares with this). */
    static final int SCREEN_CARPLAY=1;
    /** A release opens only if its press passed the gate at most this long before. */
    static final long CALL_PRESS_MS=2000L;
    /** Whether the last HookSwitch press passed the gate, and when (System.nanoTime). Cleared by every release. */
    static volatile boolean callPressIdle;
    static volatile long callPressNs;
    public static void telephony(CarPlayService cp,Object key,boolean down) {
        if(!CALL_KEY_ON)return;
        try {
            if(cp==null||!(key instanceof Enum)||!"HookSwitch".equals(((Enum<?>)key).name()))return;
            boolean wireless=Bridge.sCpWireless||Bridge.sCpClient;
            int[] state=new int[] {-1,-1,-1},gate=new int[] {-1,-1,-1,-1,-1};
            int open=0;
            if(wireless) { state=dipoState(cp);gate=stockKeyGate(); }
            boolean idle=wireless&&state[0]==1&&state[1]==0&&state[2]==0
                    &&gate[0]==SCREEN_CARPLAY&&gate[1]==0&&gate[3]==0&&gate[4]==0;
            // The Bluetooth call check asks the BT service (getMobisBTStatus), which stock skips on screen 1: ask it
            // last, only when everything else already passed.
            if(idle) { gate[2]=btCall();idle=gate[2]==0; }
            long now=System.nanoTime();
            if(down) { callPressIdle=idle;callPressNs=now; }
            else {
                long age=now-callPressNs;
                boolean pressIdle=callPressIdle&&age>=0L&&age<=CALL_PRESS_MS*1000000L;
                callPressIdle=false;
                if(idle&&pressIdle) { if(openPhone(cp))open=1;else open=2; }
                else if(idle)open=3;
            }
            keyLine(down,wireless,state,gate,open);
        } catch(Throwable error) { }
    }
    /** DiPOManager current stat, DiPOMode phone call and speech, by name; -1 each when unreadable. */
    static int[] dipoState(Context context) {
        int[] out=new int[] {-1,-1,-1};
        try {
            Object dipo=context.getSystemService("dipo");
            if(dipo==null)return out;
            out[0]=small(DiPOManager.class.getMethod("getCurrentDiPOStat").invoke(dipo));
            Object mode=DiPOManager.class.getMethod("getCurrentDiPOMode").invoke(dipo);
            if(mode==null)return out;
            Class<?> type=Class.forName("android.dipo.DiPOMode");
            out[1]=small(type.getMethod("getPhoneCall").invoke(mode));
            out[2]=small(type.getMethod("getSpeech").invoke(mode));
        } catch(Throwable error) { }
        return out;
    }
    /** The rest of the stock key-up gate, read from the live DipoService (static field at) by name: {screen, CarPlay
     * call, Bluetooth call (-1 here, btCall() fills it later), long press, rear view}; -1 for a value not read. Fields
     * only, never a synchronized DipoService method (fM() and fL() take the service monitor), so the key thread takes no
     * new lock: dY is the mode holder that fM() returns, fI the ModeManager of fL(), fP the PgsManager, hK the
     * long-press flag. CarPlay call is stock co(): call status not 0 or phone call 1. Rear view is isRearViewOn()
     * without isFrontViewOn(), as in stock. */
    static int[] stockKeyGate() {
        int[] out=new int[] {-1,-1,-1,-1,-1};
        try {
            Class<?> type=Class.forName("com.daudio.app.dipo.service.DipoService");
            Object service=read(type,"at",null);
            if(service==null)return out;
            Object mode=read(type,"dY",service);
            if(mode!=null) {
                out[0]=small(mode.getClass().getMethod("getScreen").invoke(mode));
                int status=small(mode.getClass().getMethod("getCallStatus").invoke(mode));
                int phone=small(mode.getClass().getMethod("getPhoneCall").invoke(mode));
                if(status>=0&&phone>=0)out[1]=status!=0||phone==1?1:0;
            }
            out[3]=flag(read(type,"hK",service));
            Object modes=read(type,"fI",service);
            if(modes!=null) {
                int rear=flag(modes.getClass().getMethod("isRearViewOn").invoke(modes));
                if(rear==0)out[4]=0;
                else if(rear==1) {
                    Object pgs=read(type,"fP",service);
                    int front=pgs==null?-1:flag(pgs.getClass().getMethod("isFrontViewOn").invoke(pgs));
                    if(front>=0)out[4]=front==1?0:1;
                }
            }
        } catch(Throwable error) { }
        return out;
    }
    /** Stock i/f.a: the Bluetooth call helper gi of DipoService reports a call (bf()); 1 yes, 0 no (gi null too, as
     * in stock), -1 unreadable. */
    static int btCall() {
        try {
            Class<?> type=Class.forName("com.daudio.app.dipo.service.DipoService");
            Object service=read(type,"at",null);
            if(service==null)return -1;
            Object bt=read(type,"gi",service);
            return bt==null?0:flag(bt.getClass().getMethod("bf").invoke(bt));
        } catch(Throwable error) { return -1; }
    }
    static Object read(Class<?> type,String name,Object target) throws Exception {
        java.lang.reflect.Field field=stockField(type,name);
        field.setAccessible(true);
        return field.get(target);
    }
    static final String DIPO_SERVICE="com.daudio.app.dipo.service.DipoService";
    static final int DIPO_V039=39, DIPO_V040=40;
    /** HKMC_DiPO 260902 (V039) -> 261103 (V040) for every stock field this class reads by name:
     * {V039 declaring class, V039 name, V040 declaring class, V040 name, V040 declared type}. Names shift by one or
     * two (fH->fI while fI->fJ, at->au, jo->jq, the listener q.R -> r.S), so a V039 name is never tried on V040 and a
     * V040 name never on V039: one layout decision, then that firmware's exact name and declared type. */
    static final String[][] DIPO_V040_FIELDS={
        {DIPO_SERVICE,"at",DIPO_SERVICE,"au",DIPO_SERVICE},
        {DIPO_SERVICE,"jo",DIPO_SERVICE,"jq","boolean"},
        {DIPO_SERVICE,"dY",DIPO_SERVICE,"dZ","com.daudio.app.dipo.service.j"},
        {DIPO_SERVICE,"hK",DIPO_SERVICE,"hM","boolean"},
        {DIPO_SERVICE,"fI",DIPO_SERVICE,"fJ","com.hkmc.mode.ModeManager"},
        {DIPO_SERVICE,"fP",DIPO_SERVICE,"fQ","com.hkmc.pgs.PgsManager"},
        {DIPO_SERVICE,"gi",DIPO_SERVICE,"gj","com.daudio.app.dipo.f.c"},
        {DIPO_SERVICE,"gD",DIPO_SERVICE,"gE","boolean"},
        {DIPO_SERVICE,"iD",DIPO_SERVICE,"iF","boolean"},
        {DIPO_SERVICE,"iq",DIPO_SERVICE,"is","com.daudio.app.dipo.i.h"},
        {DIPO_SERVICE,"in",DIPO_SERVICE,"ip","com.daudio.app.dipo.i.e"},
        {DIPO_SERVICE,"go",DIPO_SERVICE,"gp","boolean"},
        {DIPO_SERVICE,"fK",DIPO_SERVICE,"fL","android.media.AudioManager"},
        {DIPO_SERVICE,"fH",DIPO_SERVICE,"fI","com.daudio.app.dipo.e.b"},
        {DIPO_SERVICE,"jV",DIPO_SERVICE,"jX","com.daudio.app.dipo.service.ao"},
        {"com.daudio.app.dipo.service.q","R","com.daudio.app.dipo.service.r","S",DIPO_SERVICE},
        {"com.daudio.app.dipo.e.b","ar","com.daudio.app.dipo.e.b","as","com.daudio.app.dipo.telechips.CarPlayOwner"},
        {"com.daudio.app.dipo.e.b","ah","com.daudio.app.dipo.e.b","ai","com.daudio.app.dipo.e.u"},
        {"com.daudio.app.dipo.e.b","ac","com.daudio.app.dipo.e.b","ad","com.tcc.iap2.IIap2Service"},
        {"com.daudio.app.dipo.e.b","al","com.daudio.app.dipo.e.b","am","com.daudio.app.dipo.telechips.CarPlayService"},
        {"com.daudio.app.dipo.f.c","dw","com.daudio.app.dipo.f.c","dx","com.broadcom.bt.hfdevice.BluetoothHfDevice"},
    };
    /** 0 not decided yet, else DIPO_V039 or DIPO_V040 for this process. */
    static volatile int dipoLayout;
    static int dipoLayout() {
        int layout=dipoLayout;
        if(layout!=0)return layout;
        try { layout=dipoLayoutOf(Class.forName(DIPO_SERVICE)); }
        catch(Throwable unavailable) { layout=DIPO_V039; }
        dipoLayout=layout;
        return layout;
    }
    /** DIPO_V040 only when every remapped DipoService field exists under its V040 name with its V040 declared type and
     * au is static; anything else keeps today's V039 names untouched (other cars' V039 builds included). */
    static int dipoLayoutOf(Class<?> service) {
        if(service==null)return DIPO_V039;
        try {
            for(String[] row:DIPO_V040_FIELDS) {
                if(!DIPO_SERVICE.equals(row[2]))continue;
                if(!row[4].equals(service.getDeclaredField(row[3]).getType().getName()))return DIPO_V039;
            }
            if(!java.lang.reflect.Modifier.isStatic(service.getDeclaredField("au").getModifiers()))return DIPO_V039;
            return DIPO_V040;
        } catch(Throwable notV040) { return DIPO_V039; }
    }
    /** The V040 row of a V039 field name read on a V040 class, or null when the field kept its name. */
    static String[] dipoV040Row(String v040Owner,String v039Name) {
        for(String[] row:DIPO_V040_FIELDS)if(row[2].equals(v040Owner)&&row[1].equals(v039Name))return row;
        return null;
    }
    /** Callers name V039 fields. On V040 a remapped field resolves to its V040 name and must carry the V040 declared
     * type; a mismatch throws, so every caller's own fail-closed path applies. */
    static java.lang.reflect.Field stockField(Class<?> type,String name) throws Exception {
        if(dipoLayout()==DIPO_V040) {
            String[] row=dipoV040Row(type.getName(),name);
            if(row!=null) {
                java.lang.reflect.Field field=type.getDeclaredField(row[3]);
                if(!row[4].equals(field.getType().getName()))throw new NoSuchFieldException(row[3]);
                return field;
            }
        }
        return type.getDeclaredField(name);
    }
    /** e/q.aM(I)V (the call direction) is aU(I)V on V040; every other e/q method kept its name. */
    static String callDirectionMethod() { return dipoLayout()==DIPO_V040?"aU":"aM"; }
    static int flag(Object value) {
        if(!(value instanceof Boolean))return -1;
        return ((Boolean)value).booleanValue()?1:0;
    }
    static int small(Object value) {
        if(!(value instanceof Integer))return -1;
        return clamp(((Integer)value).intValue(),-1L,99L);
    }
    /** As stock DipoService.Z(2): DiPO's own activity with CarPlayMode 2 and no UVO_URL. */
    static boolean openPhone(Context context) {
        try {
            Intent intent=new Intent();
            intent.setClassName(context.getPackageName(),DIPO_ACTIVITY);
            intent.addFlags(DIPO_ACTIVITY_FLAGS);
            intent.putExtra("CarPlayMode",CARPLAY_MODE_PHONE);
            intent.putExtra("UVO_URL",(String)null);
            context.startActivity(intent);
            return true;
        } catch(Throwable error) { return false; }
    }
    /** The physical CALL handler calls this only when stock defers the HookSwitch pair until release.
     * A positive result consumes that release. A ringing, active or unknown call stays with stock. */
    private static Object idlePressService;
    private static long idlePressNs, idlePressGeneration, idlePressFinals;
    private static DanpungProjectionOwner idlePressOwner;
    public static boolean openIdlePhone(Context context,int action,int flags) {
        Object priorService=idlePressService;
        DanpungProjectionOwner priorOwner=idlePressOwner;
        idlePressService=null;
        idlePressOwner=null;
        try {
            DanpungProjectionOwner owner=current;
            if(context==null||owner==null||flags!=0||(action!=0&&action!=1))return false;
            long epoch, finals;
            synchronized(owner) {
                if(owner.closing)return false;
                epoch=owner.generation;finals=owner.finals;
            }
            long now=System.nanoTime();
            if(action==1&&(priorService!=context||priorOwner!=owner||epoch!=idlePressGeneration||
                    finals!=idlePressFinals||now-idlePressNs<0||now-idlePressNs>=500000000L))return false;
            int[] mode=dipoState(context);
            if(mode[0]!=1||mode[1]!=0||mode[2]!=0||tmuCall()!=0)return false;
            int[] gate=stockKeyGate();
            if((gate[0]!=1&&gate[0]!=2)||gate[1]!=0||(action==1&&gate[3]!=0)||gate[4]!=0)return false;
            Class<?> type=Class.forName("com.daudio.app.dipo.service.DipoService");
            Object service=read(type,"at",null);
            Object bt=service==null?null:read(type,"gi",service);
            if(bt==null||read(bt.getClass(),"dw",bt)==null||btCall()!=0)return false;
            if(action==0) {
                idlePressService=context;idlePressOwner=owner;
                idlePressGeneration=epoch;idlePressFinals=finals;idlePressNs=now;
                return false;
            }
            return openPhone(context);
        } catch(Throwable ignored) { return false; }
    }
    /** callkey v=2: numbers only, while logging is on. open 0 nothing opened (a press, or the gate failed), 1 Phone app
     * opened, 2 the start threw, 3 the release passed the gate but its press did not, or no press within CALL_PRESS_MS.
     * stat/call/speech from DiPOManager, scr/cpc/lp/rv from stockKeyGate(), bt from btCall() (read only when the rest
     * passed); -1 when not read or unreadable. */
    static void keyLine(boolean down,boolean wireless,int[] state,int[] gate,int open) {
        if(!logOn())return;
        try {
            Log.i(TAG,"callkey v=2 seq="+nextCallSequence()+" down="+(down?1:0)+" wl="+(wireless?1:0)+" stat="+state[0]
                    +" scr="+gate[0]+" call="+state[1]+" cpc="+gate[1]+" speech="+state[2]+" bt="+gate[2]+" lp="+gate[3]
                    +" rv="+gate[4]+" open="+open);
        } catch(Throwable error) { }
    }
     
    static final boolean CALL_STOCK_LOG_ON=true;
    public static void callKeyStock(Object service,int action,int flags) {
        if(!CALL_STOCK_LOG_ON)return;
        if(!logOn())return;
        try {
            if(service==null)return;
            boolean wireless=Bridge.sCpWireless||Bridge.sCpClient;
            boolean up=action==1,cancel=flags==0x20,longPress=(flags&0x80)==0x80;
            // DiPOManager stat (1 after stock dipoActivated W(I), wired and wireless): the framework's isDipoConnected()
            
            int stat=service instanceof Context?dipoStat((Context)service):-1;
            int[] gate=stockKeyGate();
            int tmu=tmuCall();
            if(up&&!cancel&&gate[0]>=0&&gate[0]!=SCREEN_CARPLAY&&gate[3]==0&&gate[1]==0)gate[2]=btCall();
            stockLine(action,longPress,cancel,wireless,stat,gate,tmu,stockBranch(up,cancel,gate,tmu));
        } catch(Throwable error) { }
    }
    /** DiPOManager.getCurrentDiPOStat() by name; -1 when unreadable. */
    static int dipoStat(Context context) {
        try {
            Object dipo=context.getSystemService("dipo");
            if(dipo==null)return -1;
            return small(DiPOManager.class.getMethod("getCurrentDiPOStat").invoke(dipo));
        } catch(Throwable error) { return -1; }
    }
    /** DipoService field gD (stock fX(), "KEYCODE_CALL ignored. for tmu call"): 1 yes, 0 no, -1 unreadable. */
    static int tmuCall() {
        try {
            Class<?> type=Class.forName("com.daudio.app.dipo.service.DipoService");
            Object service=read(type,"at",null);
            if(service==null)return -1;
            return flag(read(type,"gD",service));
        } catch(Throwable error) { return -1; }
    }
    /** Our reading of the stock key-up choice (the PTT-key branch, i/e.hU() true, which this car takes from its feature
     * files; not car-checked): 0 a key-down or a cancelled key (not judged), 1 the phone path (HookSwitch or the stock
     * USE_SWRC_CUSTOM_KEY pair), 2 stock's no-call notice dd() with nothing sent to the phone, 3 ignored for a TMU call,
     * 9 a value stock needs could not be read. Stock's order: screen 1, long press, CarPlay call, Bluetooth call, rear
     * view without front view; any of them sends the key on, none of them is the notice. gate as stockKeyGate(). */
    static int stockBranch(boolean up,boolean cancel,int[] gate,int tmu) {
        if(!up||cancel)return 0;
        boolean phone=false;
        if(gate[0]<0)return 9;
        if(gate[0]==SCREEN_CARPLAY)phone=true;
        else if(gate[3]<0)return 9;
        else if(gate[3]==1)phone=true;
        else if(gate[1]<0)return 9;
        else if(gate[1]==1)phone=true;
        else if(gate[2]<0)return 9;
        else if(gate[2]==1)phone=true;
        else if(gate[4]<0)return 9;
        else if(gate[4]==1)phone=true;
        if(phone) {
            if(tmu<0)return 9;
            if(tmu==1)return 3;
            return 1;
        }
        return 2;
    }
    /** callstock v=1: numbers only, while logging is on. act the stock action (0 down, 1 up), lng the long-press flag,
     * can the cancel flag, wl wireless (Bridge flags), stat DiPOManager stat, scr/cpc/bt/lp/rv as callkey (bt -1 when stock does not ask),
     * tmu the TMU call flag, br stockBranch(). */
    static void stockLine(int action,boolean longPress,boolean cancel,boolean wireless,int stat,int[] gate,int tmu,int branch) {
        try {
            Log.i(TAG,"callstock v=1 seq="+nextCallSequence()+" act="+clamp(action,-1L,99L)+" lng="+(longPress?1:0)
                    +" can="+(cancel?1:0)+" wl="+(wireless?1:0)+" stat="+stat+" scr="+gate[0]+" cpc="+gate[1]+" bt="+gate[2]+" lp="+gate[3]
                    +" rv="+gate[4]+" tmu="+tmu+" br="+branch);
        } catch(Throwable error) { }
    }
    public static boolean allowAuto(String address) {
        DanpungProjectionOwner value=current;if(value==null)return true;
        try {
            int user=value.user();String normalized=normal(address);
            if(user<0||!BluetoothAdapter.checkBluetoothAddress(normalized))return false;
            if(!value.paired(normalized)) {
                synchronized(value) { value.noteAutoRefusedLocked(normalized); }
                return false;
            }
            boolean checkAa=false,earlyBuffered=false;
            synchronized(value) {
                if(!value.autoAllowedLocked(normalized,user)) {
                    if(value.bufferEarlySppLocked(normalized,user))earlyBuffered=true;
                    else { value.noteAutoRefusedLocked(normalized);return false; }
                } else if(!value.explicitApprovedForLocked(normalized,user)&&!value.sessionActiveLocked()) {
                    checkAa=true;
                }
            }
            if(earlyBuffered) { log("cp early spp buffered while selection verifying");return false; }
            if(checkAa&&isAaProjectionActive()) {
                boolean skip=false,buffered=false,fresh=false;
                synchronized(value) {
                    if(!value.autoAllowedLocked(normalized,user)) { value.noteAutoRefusedLocked(normalized);return false; }
                    if(!value.explicitApprovedForLocked(normalized,user)&&!value.sessionActiveLocked()) {
                        if(value.freshBondApprovedLocked(normalized,user))fresh=true;
                        else if(value.bufferEarlySppLocked(normalized,user))buffered=true;
                        else { value.lastBlockedPeer=normalized;value.noteAutoRefusedLocked(normalized);skip=true; }
                    }
                }
                if(fresh) { log(FRESH_BOND_AA_LINE);return true; }
                if(buffered) { log("cp early spp buffered while selection verifying");return false; }
                if(skip) { log("cp auto attach skipped while aa active");return false; }
            }
            return true;
        } catch(Exception error) { log("automatic peer unavailable");return false; }
    }
    boolean autoAllowedLocked(String address,int user) {
        if(current!=this||closing||user<0||deleted.containsKey(address)
                ||blocked.containsKey(user+":"+address))return false;
        if(explicitConnect!=null&&(explicitConnect.user!=user||!same(address,explicitConnect.address)))return false;
        return active==null||!nativeStarted||nativeFinalized||active.user==user&&same(address,active.address);
    }
    void post(int operation,Peer peer) {
        long token;synchronized(this) { token=generation; }
        postFor(token,operation,peer);
    }
    boolean postFor(long token,int operation,Peer peer) { return postFor(token,operation,peer,0); }
    /** Work that asks for a native end carries its own reason, so two requests cannot swap theirs. */
    void postStop(int operation,Peer peer,int why) {
        long token;synchronized(this) { token=generation; }
        postFor(token,operation,peer,why);
    }
    boolean postFor(long token,int operation,Peer peer,int why) {
        if(worker==null||!worker.post(new Work(this,token,operation,peer,why))) { log("worker rejected operation");return false; }
        return true;
    }
    void postDelayed(int operation,Peer peer,long delay) {
        long token;synchronized(this) { token=generation; }
        postDelayedFor(token,operation,peer,delay);
    }
    boolean postDelayedFor(long token,int operation,Peer peer,long delay) {
        if(worker==null||!worker.postDelayed(new Work(this,token,operation,peer,0),delay)) { log("worker rejected delayed operation");return false; }
        return true;
    }
    static final class Work implements Runnable {
        final DanpungProjectionOwner owner;final long generation;final int operation;final Peer peer;final int why;
        Work(DanpungProjectionOwner owner,long generation,int operation,Peer peer,int why) {
            this.owner=owner;this.generation=generation;this.operation=operation;this.peer=peer;this.why=why;
        }
        public void run() { owner.run(generation,operation,peer,why); }
    }
    boolean validLocked(long token) { return current==this&&!closing&&generation==token; }
    boolean valid(long token) { synchronized(this) { return validLocked(token); } }
    boolean alive() { synchronized(this) { return current==this&&!closing; } }
    int user() {
        if(!Feature.hasFeature("com.hkmc.software.user.profile"))return 0;
        return profile==null?-1:profile.getUserType();
    }
    boolean paired(String address) {
        if(!BluetoothAdapter.checkBluetoothAddress(address))return false;
        BluetoothAdapter adapter=BluetoothAdapter.getDefaultAdapter();
        return adapter!=null&&adapter.getRemoteDevice(address).getBondState()==BluetoothDevice.BOND_BONDED;
    }
    boolean activated() {
        DiPOManager dipo=(DiPOManager)service.getSystemService("dipo");
        return dipo==null||dipo.isDiPOActivated();
    }
    boolean slotMatches(Peer peer,String address,String serial,int user) {
        if(peer==null)return false;
        if(user>=0&&peer.user!=user)return false;
        if(!same(address,peer.address))return false;
        if(present(serial)&&!"null".equals(serial)&&present(peer.deviceId)&&!same(serial,peer.deviceId))return false;
        return true;
    }
    Peer matching(int type,String address,String serial,int transfer) {
        if(type!=1||transfer!=1)return null;
        int currentUser=-1;
        try { currentUser=user(); } catch(Exception ignored) { }
        synchronized(this) {
            if(closing)return null;
            if(active!=null&&!nativeFinalized&&active.generation==generation&&slotMatches(active,address,serial,currentUser))return active;
            if(explicitConnect!=null&&explicitConnect.generation==generation&&slotMatches(explicitConnect,address,serial,currentUser))return explicitConnect;
            if(connectRequest!=null&&connectRequest.generation==generation&&slotMatches(connectRequest,address,serial,currentUser))return connectRequest;
            if(deferredAttempt!=null&&slotMatches(deferredAttempt.peer,address,serial,currentUser))return deferredAttempt.peer;
            return null;
        }
    }
    @Override public void disconnectPP(int type,String address,String serial,int transfer) {
        cancelConnectionPP(type,address,serial,transfer);
    }
    @Override public void cancelConnectionPP(int type,String address,String serial,int transfer) {
        if(type==1&&transfer==0&&(present(address)||present(serial))) {
            boolean wired=false;
            synchronized(this) { if(!closing&&(Bridge.sUsb||nativeWired||active==null)&&explicitConnect==null&&!nativeStarted)wired=true; }
            if(wired)postStop(16,null,WHY_WIRED_SWITCH);
            return;
        }
        if(type!=1||transfer!=1)return;
        int currentUser=-1;
        try { currentUser=user(); } catch(Exception ignored) { }
        Peer activeMatch=null;long activeGen=0L;
        synchronized(this) {
            if(closing)return;
            // Match pending, deferred, and active/approved slots independently by (peer, attempt, user).
            if(pendingAttempt!=null&&slotMatches(pendingAttempt.peer,address,serial,currentUser)) {
                blocked.put(pendingAttempt.peer.key(),Boolean.TRUE);
                pendingAttempt.state=ATTEMPT_REVOKED;
                pendingAttempt=null;
                connectRequest=null;
            } else if(connectRequest!=null&&slotMatches(connectRequest,address,serial,currentUser)) {
                blocked.put(connectRequest.key(),Boolean.TRUE);
                connectRequest=null;
            }
            if(deferredAttempt!=null&&slotMatches(deferredAttempt.peer,address,serial,currentUser)) {
                blocked.put(deferredAttempt.peer.key(),Boolean.TRUE);
                deferredAttempt.state=ATTEMPT_REVOKED;
                deferredAttempt=null;
            }
            if(active!=null&&!nativeFinalized&&active.generation==generation&&slotMatches(active,address,serial,currentUser)) {
                activeMatch=active;activeGen=active.generation;
            } else if(explicitConnect!=null&&explicitConnect.generation==generation&&slotMatches(explicitConnect,address,serial,currentUser)) {
                activeMatch=explicitConnect;activeGen=explicitConnect.generation;
            }
            if(activeMatch!=null)blocked.put(activeMatch.key(),Boolean.TRUE);
        }
        if(activeMatch!=null)postFor(activeGen,3,activeMatch,WHY_REQUESTED);
    }
    @Override public void connectPP(int type,String address,String serial,int transfer) {
        if(type!=1||transfer!=1||!BluetoothAdapter.checkBluetoothAddress(normal(address)))return;
        try {
            int user=user();if(user<0)return;Peer peer;Attempt attempt;long tok;
            synchronized(this) {
                peer=known.get(user+":"+normal(address));
                if(closing)return;
                if(peer==null)peer=new Peer(normal(address),serial==null?"":serial,"","",user,generation,false);
                else {
                    if(present(serial)&&!"null".equals(serial)&&!same(serial,peer.deviceId))return;
                    peer=new Peer(peer.address,peer.deviceId,peer.mac,peer.name,peer.user,generation);
                }
                Attempt prev=pendingAttempt;
                attempt=new Attempt(++attemptSeq,peer,System.nanoTime(),ATTEMPT_VERIFYING);
                if(prev!=null&&prev.state==ATTEMPT_VERIFYING&&prev.earlySppSeen
                        &&prev.peer.user==user&&same(prev.peer.address,peer.address)) {
                    attempt.earlySppSeen=true;attempt.earlySppNs=prev.earlySppNs;
                }
                pendingAttempt=attempt;
                connectRequest=peer;
                tok=generation;
            }
            if(!postFor(tok,1,peer))revokePendingAttempt(attempt);
        } catch(Exception error) { log("connect request unavailable"); }
    }
    @Override public void runningPP() { post(6,null); }

    /** One Binder object per process. The OEM removal code compares proxy
     * identity, so service recreation must never append another listener.
     * A destroyed owner is inert; a recreated service binds through current.
     */
    static final class Actions extends IPPActionListener.Stub {
        IPPManager manager;
        IBinder boundBinder;
        long bindGen;
        int bindState;
        Thread inFlightThread;
        BinderDeath deathRecipient;
        boolean attempted, registered;
        void onBinderDied(IBinder deadBinder,long gen) {
            boolean cleared=false;
            synchronized(this) {
                if(boundBinder!=deadBinder||bindGen!=gen)return;
                boundBinder=null;manager=null;deathRecipient=null;
                bindState=BIND_NONE;attempted=false;registered=false;inFlightThread=null;
                cleared=true;
                notifyAll();
            }
            if(cleared) {
                DanpungProjectionOwner value=current;
                if(value!=null)value.onPpBinderChanged();
            }
        }
        @Override public void connectPP(int type,String address,String serial,int transfer) {
            DanpungProjectionOwner value=current;
            if(value!=null)value.connectPP(type,address,serial,transfer);
        }
        @Override public void disconnectPP(int type,String address,String serial,int transfer) {
            DanpungProjectionOwner value=current;
            if(value!=null)value.disconnectPP(type,address,serial,transfer);
        }
        @Override public void cancelConnectionPP(int type,String address,String serial,int transfer) {
            DanpungProjectionOwner value=current;
            if(value!=null)value.cancelConnectionPP(type,address,serial,transfer);
        }
        @Override public void runningPP() {
            DanpungProjectionOwner value=current;if(value!=null)value.runningPP();
        }
    }

    static boolean binderAlive(IBinder binder) {
        if(binder==null)return false;
        try {
            if(binder.isBinderAlive())return true;
            return false;
        } catch(NullPointerException proxyVoid) { return true; }
        catch(Throwable error) { return false; }
    }
    static boolean linkDeath(IBinder binder,IBinder.DeathRecipient recipient) {
        if(binder==null||recipient==null)return false;
        try { binder.linkToDeath(recipient,0);return true; }
        catch(android.os.RemoteException dead) { return false; }
        catch(Throwable ignored) { return true; }
    }
    static void unlinkDeath(IBinder binder,IBinder.DeathRecipient recipient) {
        if(binder==null||recipient==null)return;
        try { binder.unlinkToDeath(recipient,0); } catch(Throwable ignored) { }
    }
    void onPpBinderChanged() {
        boolean live=false;
        synchronized(this) {
            if(closing)return;
            if(!nativeFinalized) {
                readyPosted=false;status3Attempted=false;status3Confirmed=false;
                connectedPosted=false;confirmedBindGen=-1L;
                if(!nativeWired&&active!=null&&nativeStarted&&!disconnectRequested&&!endPosted)live=true;
            }
        }
        if(live)post(0,null);
    }
    boolean register() throws Exception {
        if(!alive())return false;
        long waits=0L;
        IPPManager mgr=null;
        long confirmedGen=-1L;
        boolean newlyBound=false;
        while(true) {
            IBinder raw=ServiceManager.getService("phoneprojection");
            if(raw==null) {
                synchronized(actions) {
                    if(actions.boundBinder==null) { manager=null;managerBindGen=-1L; }
                }
                return false;
            }
            if(!binderAlive(raw)) {
                synchronized(actions) {
                    if(actions.boundBinder==raw) {
                        actions.boundBinder=null;actions.manager=null;actions.deathRecipient=null;
                        actions.bindState=BIND_NONE;actions.attempted=false;actions.registered=false;actions.inFlightThread=null;
                        actions.notifyAll();
                    }
                    if(actions.boundBinder==null) { manager=null;managerBindGen=-1L; }
                }
                return false;
            }
            IBinder oldBinder=null;BinderDeath oldDeath=null;BinderDeath newDeath=null;
            long gen=0L;boolean needRegister=false;boolean waitAndRetry=false;
            synchronized(actions) {
                boolean activeSlot=actions.manager!=null&&(actions.attempted||actions.registered||actions.bindState==BIND_IN_FLIGHT);
                if(activeSlot&&actions.boundBinder==raw) {
                    if(actions.bindState==BIND_CONFIRMED) {
                        mgr=actions.manager;confirmedGen=actions.bindGen;
                    } else if(actions.bindState==BIND_UNKNOWN) {
                        return false;
                    } else if(actions.bindState==BIND_IN_FLIGHT) {
                        if(actions.inFlightThread==Thread.currentThread())return false;
                        if(waits>=10L)return false;
                        waits+=1L;
                        try { actions.wait(200L); } catch(InterruptedException interrupted) { Thread.currentThread().interrupt();return false; }
                        waitAndRetry=true;
                    }
                }
                if(!waitAndRetry&&mgr==null) {
                    if(actions.boundBinder!=null&&actions.boundBinder!=raw&&binderAlive(actions.boundBinder)) {
                        IBinder latest=null;
                        try { latest=ServiceManager.getService("phoneprojection"); } catch(Throwable ignored) { }
                        if(latest!=null&&latest!=raw) {
                            if(waits>=10L)return false;
                            waits+=1L;
                            waitAndRetry=true;
                        }
                    }
                    if(!waitAndRetry) {
                        IPPManager candidate=IPPManager.Stub.asInterface(raw);
                        if(candidate==null)return false;
                        oldBinder=actions.boundBinder;oldDeath=actions.deathRecipient;
                        gen=++actions.bindGen;
                        actions.boundBinder=raw;actions.manager=candidate;
                        newDeath=new BinderDeath(raw,gen);actions.deathRecipient=newDeath;
                        actions.bindState=BIND_IN_FLIGHT;actions.attempted=true;actions.registered=false;
                        actions.inFlightThread=Thread.currentThread();
                        mgr=candidate;confirmedGen=gen;needRegister=true;
                    }
                }
            }
            if(waitAndRetry)continue;
            if(needRegister) {
                if(oldBinder!=null&&oldBinder!=raw&&oldDeath!=null)unlinkDeath(oldBinder,oldDeath);
                if(!linkDeath(raw,newDeath)) {
                    synchronized(actions) {
                        if(actions.bindGen==gen&&actions.boundBinder==raw&&actions.bindState==BIND_IN_FLIGHT) {
                            actions.boundBinder=null;actions.manager=null;actions.deathRecipient=null;
                            actions.bindState=BIND_NONE;actions.attempted=false;actions.registered=false;actions.inFlightThread=null;
                            actions.notifyAll();
                        }
                    }
                    return false;
                }
                try {
                    // OEM service does not deduplicate. Never retry an uncertain add on the same live binder.
                    mgr.addPPActionListener(actions);
                } catch(Exception error) {
                    boolean stillAlive=binderAlive(raw);
                    synchronized(actions) {
                        if(actions.bindGen==gen&&actions.boundBinder==raw&&actions.bindState==BIND_IN_FLIGHT) {
                            actions.inFlightThread=null;
                            if(stillAlive) {
                                actions.bindState=BIND_UNKNOWN;actions.registered=false;
                            } else {
                                actions.boundBinder=null;actions.manager=null;actions.deathRecipient=null;
                                actions.bindState=BIND_NONE;actions.attempted=false;actions.registered=false;
                            }
                            actions.notifyAll();
                        }
                    }
                    throw error;
                }
                boolean confirmed=false;
                synchronized(actions) {
                    if(actions.bindGen==gen&&actions.boundBinder==raw&&actions.bindState==BIND_IN_FLIGHT) {
                        actions.bindState=BIND_CONFIRMED;actions.registered=true;actions.inFlightThread=null;
                        actions.notifyAll();confirmed=true;
                    } else if(actions.inFlightThread==Thread.currentThread()) {
                        actions.inFlightThread=null;actions.notifyAll();
                    }
                }
                if(!confirmed) {
                    if(waits>=10L)return false;
                    waits+=1L;mgr=null;confirmedGen=-1L;newlyBound=false;
                    continue;
                }
                newlyBound=true;
            }
            boolean committed=false;
            synchronized(actions) {
                if(actions.bindGen==confirmedGen&&actions.bindState==BIND_CONFIRMED&&actions.manager==mgr) {
                    if(confirmedGen>=managerBindGen) {
                        manager=mgr;
                        managerBindGen=confirmedGen;
                    }
                    committed=true;
                }
            }
            if(!committed) {
                if(waits>=10L)return false;
                waits+=1L;mgr=null;confirmedGen=-1L;newlyBound=false;
                continue;
            }
            break;
        }
        if(manager==null)return false;
        if(newlyBound) {
            synchronized(this) {
                if(!closing&&!nativeFinalized&&confirmedBindGen>=0L&&confirmedBindGen!=confirmedGen) {
                    readyPosted=false;status3Attempted=false;status3Confirmed=false;
                    connectedPosted=false;confirmedBindGen=-1L;
                }
            }
        }
        boolean needReceiver=false;
        synchronized(this) {
            if(!closing&&!receiverRegistered) { receiverRegistered=true;needReceiver=true; }
        }
        if(needReceiver) {
            try { service.registerReceiver(bonds,new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)); }
            catch(Exception error) {
                synchronized(this) { receiverRegistered=false; }
                throw error;
            }
        }
        return alive();
    }
    WLDeviceInfo info(Peer peer) {
        return new WLDeviceInfo(peer.address,peer.name,peer.mac,peer.deviceId,peer.user,1,1,false,true,true);
    }
    boolean matches(WLDeviceInfo info,Peer peer) {
        return info!=null&&same(info.getWLDevBtAddr(),peer.address)
                &&(!present(info.getWLDevSerialNum())||"null".equals(info.getWLDevSerialNum())
                    ||!peer.learned&&(!present(peer.deviceId)||"null".equals(peer.deviceId))
                    ||same(info.getWLDevSerialNum(),peer.deviceId))&&info.getWLDevUserType()==peer.user
                &&info.getWLDType()==1&&info.getWLTransferType()==1;
    }
    boolean owns(long token,Peer peer) {
        synchronized(this) { return validLocked(token)&&active==peer; }
    }
    boolean connected(long token,Peer peer) {
        synchronized(this) {
            return validLocked(token)&&active==peer&&nativeStarted&&!nativeFinalized
                    &&!disconnectRequested&&!blocked.containsKey(peer.key())&&!deleted.containsKey(peer.address);
        }
    }
    void quiet(long token,String text) {
        if(token==quietToken&&text.equals(quietText))return;
        quietToken=token;quietText=text;log(text);
    }
    /** Queries remote PPService's currently connected CP address via reflection.
     * Returns null if method is unsupported (host double) or failed; "" if none; else normalized BT address. */
    static String queryCpConnectedAddress(IPPManager mgr) {
        if(mgr==null)return null;
        try {
            Object value=mgr.getClass().getMethod("getCPConnectedBTAddress").invoke(mgr);
            if(value==null)return "";
            return normal(String.valueOf(value));
        } catch(Throwable ignored) { return null; }
    }
    void publish(long token,boolean refresh) throws Exception {
        Peer peer;boolean end,posted,readyDone,s3Attempted,s3Confirmed;String why=null;
        long curBindGen=managerBindGen;
        synchronized(this) {
            peer=active;end=nativeFinalized;posted=connectedPosted;
            boolean sameBind=confirmedBindGen==curBindGen&&curBindGen>=0L;
            if(!end&&confirmedBindGen>=0L&&!sameBind) {
                readyPosted=false;status3Attempted=false;status3Confirmed=false;connectedPosted=false;confirmedBindGen=-1L;
                posted=false;
            }
            readyDone=readyPosted;s3Attempted=status3Attempted;s3Confirmed=status3Confirmed;
            if(!validLocked(token))why="publish silent 1";
            else if(aaSuppressedGen==token)why="publish silent 24";
            else if(peer==null)why="publish silent 2";
            else if(endPosted)why="publish silent 3";
            else if(!end&&refresh&&(disconnectRequested||blocked.containsKey(peer.key())
                    ||deleted.containsKey(peer.address)))why="publish silent 4";
        }
        if(why!=null) { quiet(token,why);return; }
        if(end) {
            // Neither the disconnect request nor native entry alone is an ACK.
            if(!posted) {
                boolean remoteHeld=false;
                if(s3Attempted) {
                    String remoteCp=queryCpConnectedAddress(manager);
                    if(remoteCp!=null&&same(remoteCp,peer.address))remoteHeld=true;
                }
                if(!remoteHeld) { quiet(token,"publish silent 5");return; }
            }
            if(user()!=peer.user) { quiet(token,"publish silent 6");return; }
            if(activated()) { quiet(token,"publish silent 7");return; }
            long triesBefore=0L;
            synchronized(this) {
                if(validLocked(token)&&active==peer&&!endPosted&&endSubmitting!=peer
                        &&(refresh||currentEndTries<END_MAX_TRIES)) {
                    endSubmitting=peer;triesBefore=currentEndTries;
                } else why="publish silent 8";
            }
            if(why!=null) { quiet(token,why);return; }
            if(triesBefore>0L) {
                String remoteCp=queryCpConnectedAddress(manager);
                if(remoteCp!=null&&"".equals(remoteCp)) {
                    synchronized(this) {
                        if(endSubmitting==peer)endSubmitting=null;
                        if(validLocked(token)&&active==peer&&nativeFinalized) {
                            endPosted=true;explicitConnect=null;activeAttempt=null;nativeStarted=false;currentEndRetryArmed=false;
                        }
                    }
                    log("wireless end confirmed cleared on remote");
                    return;
                }
            }
            boolean scheduleRetry=false,scheduleOwed=false;
            try { manager.requestWLDeviceConnectStatusUpdate(info(peer),4); }
            catch(Exception error) {
                long nextTries=triesBefore+1L;
                synchronized(this) {
                    if(endSubmitting==peer)endSubmitting=null;
                    if(validLocked(token)&&active==peer&&nativeFinalized&&!endPosted) {
                        currentEndTries=nextTries;
                        if(currentEndTries<END_MAX_TRIES&&!currentEndRetryArmed) {
                            currentEndRetryArmed=true;scheduleRetry=true;
                        }
                    } else if(!endPosted&&nextTries<END_MAX_TRIES&&!hasOwedEndForLocked(peer)) {
                        boolean uncertain=false;
                        if(!posted&&s3Attempted)uncertain=true;
                        OwedEnd oe=new OwedEnd(peer,true,uncertain,nextTries);
                        enqueueOwedEndLocked(oe);scheduleOwed=true;
                    }
                }
                if(scheduleRetry)postDelayed(OP_END_RETRY,peer,END_RETRY_MS);
                if(scheduleOwed)scheduleOwedEndRetry();
                log("wireless end unavailable; retry scheduled");
                return;
            }
            finally { synchronized(this) { if(endSubmitting==peer)endSubmitting=null; } }
            synchronized(this) {
                if(validLocked(token)&&active==peer&&nativeFinalized) {
                    endPosted=true;explicitConnect=null;activeAttempt=null;nativeStarted=false;currentEndRetryArmed=false;
                }
            }
            log("wireless end submitted after inactive barrier");return;
        }
        if(s3Confirmed&&!refresh) { quiet(token,"publish silent 9");return; }
        if(!connected(token,peer)) { quiet(token,"publish silent 10");return; }
        if(user()!=peer.user) { quiet(token,"publish silent 11");return; }
        if(!paired(peer.address)) { quiet(token,"publish silent 12");return; }
        if(!activated()) { quiet(token,"publish silent 13");return; }
        WLDeviceInfo record=manager.getWLDeviceInfo(peer.address,peer.deviceId,peer.user);
        if(!connected(token,peer)) { quiet(token,"publish silent 14");return; }
        if(record==null) {
            boolean fresh=false;
            synchronized(this) {
                if(!validLocked(token)||active!=peer)why="publish silent 15";
                else if(deleted.containsKey(peer.address)) { blocked.put(peer.key(),Boolean.TRUE);why="publish silent 16"; }
                else if(known.containsKey(peer.key())) {
                    // A record removed while this session was published stays refused.
                    if(connectedPosted||blocked.containsKey(peer.key())) { blocked.put(peer.key(),Boolean.TRUE);why="publish silent 17"; }
                    else {
                        // published: CP-only DB delete between sessions; register again like stock.
                        known.remove(peer.key());fresh=true;
                    }
                }
            }
            if(why!=null) { quiet(token,why);return; }
            if(fresh)log("r4 CP record deleted between sessions; registering again like stock");
            if(!paired(peer.address)||user()!=peer.user||!connected(token,peer)) { quiet(token,"publish silent 18");return; }
            manager.requestWLDeviceInfoAdd(info(peer));
            if(!connected(token,peer)) { quiet(token,"publish silent 19");return; }
            record=manager.getWLDeviceInfo(peer.address,peer.deviceId,peer.user);
        }
        // No update overwrites a pre-existing record or its preferences.
        if(record==null) { quiet(token,"publish silent 20");return; }
        if(!matches(record,peer)) { quiet(token,"publish silent 21");return; }
        if(!connected(token,peer)) { quiet(token,"publish silent 22");return; }
        if(user()!=peer.user) { quiet(token,"publish silent 11");return; }
        if(s3Attempted&&!s3Confirmed&&!refresh) {
            String remoteCp=queryCpConnectedAddress(manager);
            if(remoteCp!=null&&same(remoteCp,peer.address)) {
                if(user()!=peer.user||!connected(token,peer)) { quiet(token,"publish silent 11");return; }
                synchronized(this) {
                    if(validLocked(token)&&active==peer) {
                        readyPosted=true;status3Confirmed=true;connectedPosted=true;confirmedBindGen=curBindGen;
                        ambiguousFinalizeGen=-1L;ambiguousRecheckTries=0L;ambiguousRecheckArmed=false;
                        known.put(peer.key(),peer);explicitConnect=null;activeAttempt=null;deferredAttempt=null;
                        dropSamePeerOwedEndsLocked(peer);consumeFreshBondLocked(peer);
                    }
                }
                log("wireless connected confirmed from remote state");
                armPhoneServices(token);
                return;
            }
        }
        if(!readyDone||refresh) {
            if(user()!=peer.user||!connected(token,peer)) { quiet(token,"publish silent 11");return; }
            manager.requestWLDeviceReadyStatusUpdate(record,1);
            synchronized(this) { if(validLocked(token)&&active==peer)readyPosted=true; }
        }
        if(!connected(token,peer)||!paired(peer.address)||user()!=peer.user||!activated()) { quiet(token,"publish silent 23");return; }
        synchronized(this) { if(validLocked(token)&&active==peer)status3Attempted=true; }
        manager.requestWLDeviceConnectStatusUpdate(record,3);
        synchronized(this) {
            if(validLocked(token)&&active==peer) {
                status3Confirmed=true;connectedPosted=true;confirmedBindGen=curBindGen;
                ambiguousFinalizeGen=-1L;ambiguousRecheckTries=0L;ambiguousRecheckArmed=false;
                known.put(peer.key(),peer);explicitConnect=null;activeAttempt=null;deferredAttempt=null;
                dropSamePeerOwedEndsLocked(peer);consumeFreshBondLocked(peer);
            }
        }
        log("wireless connected submitted from native session");
        armPhoneServices(token);
    }
     
    boolean hasOwedEnds() {
        synchronized(this) {
            if(owedEnds.isEmpty())return false;
            return true;
        }
    }
    void scheduleOwedEndRetry() {
        boolean postNow=false;
        synchronized(this) {
            if(!closing&&!owedEnds.isEmpty()&&!endRetryScheduled) {
                endRetryScheduled=true;postNow=true;
            }
        }
        if(postNow)postDelayed(OP_END_RETRY,null,END_RETRY_MS);
    }
    void drainOwedEnds(boolean retryDue) {
        java.util.ArrayList<OwedEnd> snapshot;
        synchronized(this) {
            if(closing||owedEnds.isEmpty())return;
            snapshot=new java.util.ArrayList<OwedEnd>(owedEnds);
        }
        boolean needSchedule=false;
        for(int i=0;i<snapshot.size();i++) {
            OwedEnd oe=snapshot.get(i);
            boolean sup;long triesBefore;
            synchronized(this) {
                if(closing||!owedEnds.contains(oe)||oe.submitting)continue;
                if(active!=null&&!nativeFinalized&&status3Confirmed
                        &&active.user==oe.peer.user&&same(active.address,oe.peer.address)) {
                    owedEnds.remove(oe);syncPendingEndLocked();continue;
                }
                if(oe.tries>=END_MAX_TRIES) {
                    owedEnds.remove(oe);syncPendingEndLocked();continue;
                }
                if(!retryDue&&oe.tries>0L&&endRetryScheduled)continue;
                sup=oe.superseded;triesBefore=oe.tries;
            }
            int curUser;
            try { curUser=user(); } catch(Exception error) { needSchedule=true;continue; }
            if(curUser!=oe.peer.user) {
                synchronized(this) { owedEnds.remove(oe);syncPendingEndLocked(); }
                log("r4 owed end dropped after profile change");continue;
            }
            if(!sup) {
                boolean act;
                try { act=activated(); } catch(Exception error) { needSchedule=true;continue; }
                if(act)continue;
            }
            if(oe.uncertainStart) {
                String remoteCp=queryCpConnectedAddress(manager);
                if(remoteCp==null||"".equals(remoteCp)) {
                    synchronized(this) { owedEnds.remove(oe);syncPendingEndLocked(); }
                    continue;
                }
            } else if(triesBefore>0L) {
                String remoteCp=queryCpConnectedAddress(manager);
                if(remoteCp!=null&&"".equals(remoteCp)) {
                    synchronized(this) { owedEnds.remove(oe);syncPendingEndLocked(); }
                    log("r4 owed end already cleared on remote");continue;
                }
            }
            synchronized(this) {
                if(closing||!owedEnds.contains(oe)||oe.submitting)continue;
                oe.submitting=true;
            }
            try {
                manager.requestWLDeviceConnectStatusUpdate(info(oe.peer),4);
                synchronized(this) {
                    oe.submitting=false;
                    owedEnds.remove(oe);syncPendingEndLocked();
                }
                log("r4 previous wireless end submitted after generation change");
            } catch(Exception error) {
                synchronized(this) {
                    oe.submitting=false;
                    oe.tries+=1L;
                    if(oe.tries>=END_MAX_TRIES) {
                        owedEnds.remove(oe);syncPendingEndLocked();
                        log("r4 owed end exhausted retries; unconfirmed");
                    } else {
                        needSchedule=true;
                    }
                }
            }
        }
        if(needSchedule)scheduleOwedEndRetry();
    }
    void reconcileOwedEnds(long token) throws Exception {
        boolean retryCurrent=false;long curGen=0L;
        synchronized(this) {
            if(closing)return;
            endRetryScheduled=false;
            if(currentEndRetryArmed) {
                currentEndRetryArmed=false;
                if(nativeFinalized&&!endPosted&&active!=null) { retryCurrent=true;curGen=generation; }
            }
        }
        if(!register()) {
            if(hasOwedEnds())scheduleOwedEndRetry();
            return;
        }
        drainOwedEnds(true);
        if(retryCurrent)publish(curGen,false);
    }
    void connect(long token,Peer peer) throws Exception {
        Attempt attempt;
        synchronized(this) {
            if(pendingAttempt==null||pendingAttempt.peer!=peer||connectRequest!=peer)return;
            attempt=pendingAttempt;
        }
        if(peer==null||!valid(token))return;
        if(user()!=peer.user||!paired(peer.address)) { log("connect silent 1");return; }
        if(Bridge.sUsb) { log("connect silent 3");return; }
        boolean sameLive=false,needReconcile=false;
        long curBindGen=managerBindGen;
        synchronized(this) {
            if(validLocked(token)&&!nativeWired&&active!=null&&nativeStarted&&!nativeFinalized
                    &&!disconnectRequested&&active.user==peer.user&&same(active.address,peer.address)
                    &&(!present(peer.deviceId)||"null".equals(peer.deviceId)
                        ||!present(active.deviceId)||same(peer.deviceId,active.deviceId))) {
                sameLive=true;
                if(!status3Confirmed||confirmedBindGen!=curBindGen)needReconcile=true;
            }
        }
        if(sameLive) {
            revokePendingAttempt(attempt);
            if(needReconcile&&activated())publish(token,false);
            else log("connect silent 2");
            return;
        }
        if(activated()) { log("connect silent 2");return; }
        WLDeviceInfo record=manager.getWLDeviceInfo(peer.address,peer.deviceId,peer.user);
        if(!matches(record,peer)||!record.getWLDOnOff()) { log("connect silent 4");return; }
        if(!valid(token))return;
        String mac=record.getWLDevMacAddr(),name=record.getWLDevName();
        boolean earlySppFresh=false;long earlySppNs=0L;
        long nowNs=monoNs();
        synchronized(this) {
            if(pendingAttempt==attempt&&attempt.earlySppSeen) {
                long age=nowNs-attempt.earlySppNs;
                if(age>=0L&&age<=EARLY_SPP_BUFFER_NS) { earlySppFresh=true;earlySppNs=attempt.earlySppNs; }
            }
        }
        if(!peer.learned&&Bridge.sBtcm==null&&!earlySppFresh) { log("connect silent 5");return; }
        boolean sppConnected=false;
        if(Bridge.sBtcm!=null) {
            if(Bridge.sBtcm.IbtcmIsSppConnectedDevice(peer.address))sppConnected=true;
        } else if(earlySppFresh) {
            sppConnected=true;
        }
        long next=0L;boolean superseded=false,carried=false,follow=false,detach=false,dropped=false,deferred=false;Peer target=null;
        synchronized(this) {
            if(!validLocked(token)||pendingAttempt!=attempt||connectRequest!=peer||deleted.containsKey(peer.address))return;
            boolean oldProfileUnposted=!connectedPosted
                    &&((explicitConnect!=null&&explicitConnect.user!=peer.user)
                        ||(active!=null&&active.user!=peer.user)
                        ||(sessionOriginUser>=0&&sessionOriginUser!=peer.user));
            if(oldProfileUnposted) {
                if(deferredAttempt!=null&&deferredAttempt.peer.user!=peer.user)deferredAttempt=null;
                superseded=true;
            } else if(!nativeFinalized&&createdSeen&&!connectedPosted&&!nativeWired&&!Bridge.sUsb) {
                // Keep single latest valid selection while unposted created() session negotiates; no forced abort.
                Peer defPeer=new Peer(peer.address,peer.deviceId,mac,name,peer.user,generation,peer.learned);
                deferredAttempt=new Attempt(attempt.id,defPeer,attempt.createdNs,ATTEMPT_DEFERRED);
                pendingAttempt=null;connectRequest=null;
                deferred=true;
            } else if(explicitConnect!=null&&!nativeFinalized) {
                superseded=true;
            }
            if(!deferred) {
                carried=carryEndLocked();
                if(shouldRetirePreviousLocked(nowNs)) {
                    retirePreviousLocked(nowNs);
                }
                markOwedEndsSupersededLocked();
                cancelRouteLocked();
                cancelScreenLocked();
                generation++;next=generation;createdAtNs=0L;createdSeen=false;nativeStarted=false;nativeFinalized=false;
                nativeWired=false;wiredGen=-1L;
                connectedPosted=false;endPosted=false;failedFinalizeOwed=false;
                readyPosted=false;status3Attempted=false;status3Confirmed=false;confirmedBindGen=-1L;
                currentEndTries=0L;currentEndRetryArmed=false;
                disconnectRequested=false;detachSent=false;active=null;
                retiredDuringGen=-1L;retiredDuringAtNs=0L;
                ambiguousFinalizeGen=-1L;ambiguousRecheckTries=0L;ambiguousRecheckArmed=false;
                pendingAmbiguousFinalizeGen=-1L;unattributedStatusEndGen=-1L;activeEndAttributed=false;
                sessionOriginUser=peer.user;pendingOriginUser=-1;
                Peer approved=new Peer(peer.address,peer.deviceId,mac,name,peer.user,next,peer.learned);
                explicitConnect=approved;explicitSpent=0L;
                if(freshBondAddr!=null&&!same(freshBondAddr,peer.address))clearFreshBondLocked();
                selectedAutoGeneration=next;
                activeAttempt=new Attempt(attempt.id,approved,attempt.createdNs,ATTEMPT_APPROVED);
                activeAttempt.earlySppSeen=earlySppFresh;
                activeAttempt.earlySppNs=earlySppNs;
                pendingAttempt=null;connectRequest=null;
                if(deferredAttempt!=null&&deferredAttempt.peer.user==peer.user&&same(deferredAttempt.peer.address,peer.address))deferredAttempt=null;
                handshake=null;pendingHandshake=peer.learned?peer.address:null;blocked.remove(peer.key());
                aaSuppressedGen=-1L;if(same(lastBlockedPeer,peer.address))lastBlockedPeer=null;
                queueToken=new Object();cancelTarget=null;blockedEnded=null;target=explicitConnect;held=null;
                if(fallback!=null) { fallback=null;dropped=true; }
                // while another phone's BT iAP2 attach (sSession) still routes through sAddr.
                if(peer.learned&&!Bridge.sSession&&!same(Bridge.sAddr,peer.address)) { Bridge.sAddr=peer.address;follow=true; }
            }
        }
        if(deferred) { log("cp connect deferred while unposted session in flight");return; }
        stopDropped(); 
        if(follow)log("r4 bridge address follows explicit learned peer");
        else if(peer.learned&&Bridge.sSession&&!same(Bridge.sAddr,peer.address))log("r4 bridge address kept: another phone's BT attach is live");
        if(superseded)log("r4 newer explicit connect supersedes one with no native session");
        if(carried)log("r4 previous session end carried across explicit connect");
        if(dropped)log("cp fallback cancelled");
        if(!valid(next))return;
        if(user()!=peer.user||!paired(peer.address)||activated()||Bridge.sUsb) {
            synchronized(this) {
                if(validLocked(next)&&explicitConnect==target) {
                    if(activeAttempt!=null)activeAttempt.state=ATTEMPT_REVOKED;
                    explicitConnect=null;activeAttempt=null;pendingHandshake=null;sessionOriginUser=-1;
                }
            }
            log("connect silent 6");return;
        }
        if(!peer.learned&&Bridge.sSession) {
            boolean needDetach=false;
            if(!same(Bridge.sAddr,peer.address)) {
                needDetach=true;
            } else {
                long attachNowNs=monoNs();
                synchronized(this) {
                    if(attachEnded||(!createdSeen&&!nativeStarted&&!Bridge.sCpClient&&!Bridge.sCpWireless
                            &&!btAttachPending&&attachAt!=0L&&attachNowNs-attachAt>=ATTACH_YOUNG_NS)) {
                        needDetach=true;
                        if(!bridgeGateOff())attachEnded=true;
                    }
                }
            }
            if(needDetach) {
                if(bridgeGateOff())log("r4 bridge gate off; explicit peer waits for the other phone's BT attach");
                else detach=true;
            }
        }
        // Wrapper may return Bonjour's success after native connect fails.
        // Only real started+live events publish connection success.
        CarPlayReturn result=CarPlayReturn.OK;
        try {
            if(peer.learned) {
                result=service.connectCarPlay(peer.deviceId);
                if(result==CarPlayReturn.OK&&earlySppFresh&&sppConnected&&!Bridge.sSession&&!Bridge.sUsb&&!Bridge.sCpClient&&!Bridge.sCpWireless) {
                    synchronized(this) { if(activeAttempt!=null&&activeAttempt.peer==target)activeAttempt.earlySppSeen=false; }
                    Bridge.onSppUp(peer.address);
                }
            }
            else if(detach) {
                sendDetach();
                log("r4 explicit peer supersedes another phone's BT attach; detach sent");
                postDelayed(8,target,DETACH_WAIT_MS);
            }
            else if(sppConnected) {
                synchronized(this) { if(activeAttempt!=null&&activeAttempt.peer==target)activeAttempt.earlySppSeen=false; }
                Bridge.onSppUp(peer.address);
            }
            else Bridge.scheduleSppConnect(peer.address);
        }
        catch(Exception error) {
            synchronized(this) {
                if(validLocked(next)) {
                    blocked.put(peer.key(),Boolean.TRUE);explicitConnect=null;activeAttempt=null;pendingHandshake=null;
                }
            }
            throw error;
        }
        if(result!=CarPlayReturn.OK) {
            // A definite failure. The wrapper returns Bonjour's result here, so the real code is 15.1.
            // The line stays as delivered; bootstrapOnce decides what happens to the lock.
            log("r4 explicit native connect reported error; explicit lock released, no state published");
            bootstrapOnce(next,target);return;
        }
        Peer watched;synchronized(this) { watched=explicitConnect; }
        // F6 detach path: resume() starts the watchdog once the bootstrap is requested.
        if(!detach&&watched!=null&&watched.generation==next)
            postDelayed(7,watched,watchLeft(peer.learned?EXPLICIT_NATIVE_WAIT_MS:EXPLICIT_WATCHDOG_MS));
        log(peer.learned?"explicit wireless native connect requested":"explicit paired-peer bootstrap requested");
    }
     
    void expire(long token,Peer peer) throws Exception {
        boolean released=false,ended=false,retry=false;
        synchronized(this) {
            if(peer!=null&&explicitConnect==peer&&!createdSeen&&generation==peer.generation&&!closing) {
                if(peer.learned&&fallback==null) { retry=true;explicitSpent+=EXPLICIT_NATIVE_WAIT_MS; }
                else {
                    explicitConnect=null;activeAttempt=null;released=true;
                    if(fallback==peer) { fallback=null;ended=true; }
                }
            }
        }
        if(retry) { bootstrapOnce(token,peer);return; }
        if(released) {
            log("r4 explicit connect produced no native session; explicit lock released");
            try { kr.danpung.cpc.DanpungTheme.noteWirelessBootstrap(); } catch(Throwable error) { log("theme unavailable"); }
        }
        if(ended)log("cp fallback no session");
    }
     
    void cancelExpire(long token,Peer peer) {
        synchronized(this) {
            if(peer!=null&&cancelTarget==peer&&!createdSeen&&generation==token)cancelTarget=null;
            if(peer!=null&&blockedEnded==peer)blockedEnded=null;
        }
    }
     
    long watchLeft(long most) {
        long left;synchronized(this) { left=EXPLICIT_WATCHDOG_MS-explicitSpent; }
        if(left>most)left=most;
        if(left<1L)left=1L;
        return left;
    }
    /** The bootstrap a first connect uses. SPP up leads to BT_ATTACHED, iAP2 identification and stock's
     * onTransportIdentifier, which starts native itself. */
    void bootstrapPeer(Peer peer) throws Exception {
        boolean earlyLive=false;
        long nowNs=monoNs();
        synchronized(this) {
            if(activeAttempt!=null&&activeAttempt.peer==peer&&activeAttempt.earlySppSeen) {
                activeAttempt.earlySppSeen=false;
                long age=nowNs-activeAttempt.earlySppNs;
                if(age>=0L&&age<=EARLY_SPP_BUFFER_NS)earlyLive=true;
            }
        }
        boolean sppConnected=false;
        if(Bridge.sBtcm!=null) {
            if(Bridge.sBtcm.IbtcmIsSppConnectedDevice(peer.address))sppConnected=true;
        } else if(earlyLive) {
            sppConnected=true;
        }
        if(sppConnected)Bridge.onSppUp(peer.address);
        else Bridge.scheduleSppConnect(peer.address);
    }
    void releaseFallback(Peer peer) {
        synchronized(this) {
            if(explicitConnect==peer) { explicitConnect=null;activeAttempt=null;pendingHandshake=null; }
            if(fallback==peer)fallback=null;
        }
        log("cp fallback refused");
    }
     
    void bootstrapOnce(long token,Peer peer) throws Exception {
        boolean go=false,young=false,own=false,ended=false;
        synchronized(this) {
            if(validLocked(token)&&peer!=null&&explicitConnect==peer&&!createdSeen&&fallback==null) {
                fallback=peer;go=true;
                young=Bridge.sSession&&monoNs()-attachAt<ATTACH_YOUNG_NS;
                own=same(Bridge.sAddr,peer.address);
                ended=Bridge.sSession&&attachEnded;
            }
        }
        if(!go)return;
        log("cp fallback started");
        try {
            if(user()!=peer.user||!paired(peer.address)||activated()||Bridge.sUsb||Bridge.sBtcm==null) { releaseFallback(peer);return; }
            if(young&&own&&ended) {
                log("cp fallback detaches ended attach");
                sendDetach();
                postDelayed(8,peer,DETACH_WAIT_MS);
                return;
            }
            if(young&&own) {
                postDelayed(7,peer,watchLeft(EXPLICIT_WATCHDOG_MS));
                log("cp fallback waits for live attach");
                return;
            }
            if(young) {
                releaseFallback(peer);
                // connect() put this target in the handshake slot; the attach that goes on needs its own back.
                synchronized(this) { if(pendingHandshake==null&&!createdSeen)pendingHandshake=normal(Bridge.sAddr); }
                return;
            }
            if(Bridge.sSession) {
                sendDetach();
                postDelayed(8,peer,DETACH_WAIT_MS);
                return;
            }
            postDelayed(7,peer,watchLeft(EXPLICIT_WATCHDOG_MS));
            bootstrapPeer(peer);
            log("cp fallback bootstrap requested");
        } catch(Exception error) { releaseFallback(peer);throw error; }
    }
    boolean takeExplicitDetachLocked() {
        if(detachSent||!attachCreated||!Bridge.sSession||Bridge.sCpClient||Bridge.sUsb)return false;
        detachSent=true;return true;
    }
    void endWired(int why) throws Exception {
        synchronized(this) { if(!alive()||(!Bridge.sUsb&&!nativeWired&&active!=null)||explicitConnect!=null||nativeStarted)return; }
        if(!activated())return;
        AutoCarPlay.onFinalized();
        CarPlayReturn result=service.disconnectCarPlay();
        log("wired cp disconnect requested for switch");
        stopLine(1,code(result),why);
    }
    void detachExplicit() {
        if(!alive()||Bridge.sUsb)return;
        sendDetach();
        log("cp explicit finalize detaches active bt attach");
    }
    void abortUnsolicitedAa(long token,int why) throws Exception {
        synchronized(this) {
            if(!validLocked(token)||Bridge.sUsb||nativeWired||explicitConnect!=null||connectRequest!=null
                    ||connectedPosted||disconnectRequested||nativeFinalized||freshBondSessionLocked())return;
            disconnectRequested=true;
        }
        AutoCarPlay.onFinalized();
        try { kr.danpung.cpc.DanpungTheme.cancelPreSession(); } catch(Throwable error) { log("theme unavailable"); }
        CarPlayReturn result;
        try { result=service.disconnectCarPlay(); }
        catch(Exception error) {
            synchronized(this) { if(validLocked(token))disconnectRequested=false; }
            throw error;
        }
        int rc=code(result);
        stopLine(1,rc,why);
        if(result!=CarPlayReturn.OK) {
            boolean keep=false;
            if(rc==RET_NOT_INITIALIZED) {
                boolean canStop;
                synchronized(this) { canStop=validLocked(token)&&!Bridge.sUsb&&!nativeWired&&!nativeFinalized; }
                if(canStop) {
                    int sret=stopDipoFallback();
                    stopLine(4,sret,why);
                    if(sret==0)keep=true;
                }
            }
            if(!keep) {
                synchronized(this) { if(validLocked(token))disconnectRequested=false; }
            }
        }
    }
    /** Same broadcast as Bridge.sendDetach (Bridge$6): the iAP2 server stops its BT session. */
    void sendDetach() {
        clearBtAttachPending();
        synchronized(this) {
            if(activeAttempt!=null)activeAttempt.earlySppSeen=false;
            if(pendingAttempt!=null)pendingAttempt.earlySppSeen=false;
        }
        Intent intent=new Intent("com.ev6.cpwl.BT_DETACHED");
        intent.setPackage("com.tcc.iap2server");intent.addFlags(0x10000000);
        ((Context)service).sendBroadcast(intent);
    }
     
    void resume(long token,Peer peer,int operation) throws Exception {
        boolean wait=false,forced=false,own;
        synchronized(this) {
            if(!validLocked(token)||peer==null||explicitConnect!=peer||createdSeen)return;
            explicitSpent+=DETACH_WAIT_MS; 
            own=fallback==peer; 
            if(Bridge.sSession&&(own||!same(Bridge.sAddr,peer.address)||attachEnded)) {
                if(operation!=10)wait=true;
                else { Bridge.sSession=false;forced=true; }
            }
        }
        if(wait) { postDelayed(operation==8?9:10,peer,DETACH_WAIT_MS);return; }
        if(forced)log("r4 detach not confirmed by iAP2; bridge attach flag released");
        postDelayed(7,peer,watchLeft(EXPLICIT_WATCHDOG_MS)); 
        if(!valid(token)||user()!=peer.user||!paired(peer.address)||activated()||Bridge.sUsb||Bridge.sBtcm==null)return;
        bootstrapPeer(peer);
        log(own?"cp fallback bootstrap requested":"r4 explicit paired-peer bootstrap after detach");
    }
    void disconnect(long token,Peer peer,int why) throws Exception {
        if(peer==null)return;
        boolean released=false,dropped=false,repeat=false,detach=false,boundBlocked=false;
        synchronized(this) {
            if(!validLocked(token)||Bridge.sUsb||nativeWired||(active!=peer&&explicitConnect!=peer)||nativeFinalized)return;
            
            if(disconnectRequested&&stopPeer==peer&&stopGen==token)repeat=true;
            else if(disconnectRequested)return;
        }
        if(repeat) { stopLine(8,-1,why);return; }
        synchronized(this) {
            if(!validLocked(token)||Bridge.sUsb||nativeWired||(active!=peer&&explicitConnect!=peer)
                    ||disconnectRequested||nativeFinalized)return;
            blocked.put(peer.key(),Boolean.TRUE);disconnectRequested=true;
            detach=takeExplicitDetachLocked();
            if(active==peer) { blockedEnded=peer;boundBlocked=true; }
            if(active==null&&explicitConnect==peer&&!createdSeen) {
                
                // the lock and cancel its queued bridge work; the native abort below stays.
                // Its queued bridge work is refused by the block (allowQueued then clears
                // that bridge flag; the token is kept so this cleanup still runs). A
                // late native session of it is ended in details() (cancelTarget).
                explicitConnect=null;activeAttempt=null;pendingHandshake=null;handshake=null;cancelTarget=peer;
                released=true;
                if(fallback==peer) { fallback=null;dropped=true; }
            }
        }
        resetCallStateCache();
        AutoCarPlay.onFinalized();
        if(detach) { sendDetach();log("cp explicit disconnect detaches active bt attach"); }
        if(dropped)log("cp fallback cancelled");
        if(released) {
            log("r4 explicit target cancelled before any native session; explicit lock released");
            try { kr.danpung.cpc.DanpungTheme.cancelPreSession(); } catch(Throwable error) { log("theme unavailable"); }
        }
        if(released||boundBlocked)postDelayed(15,peer,CANCEL_TARGET_MS); // bounds cancelTarget and blockedEnded
        if(!valid(token))return;
        CarPlayReturn result;
        try { result=service.disconnectCarPlay(); }
        catch(Exception error) {
            synchronized(this) { if(validLocked(token))disconnectRequested=false; }
            throw error;
        }
        boolean ladder=false, stopDipo=false;
        int rc=code(result);
        if(result!=CarPlayReturn.OK) {
            synchronized(this) {
                if(validLocked(token)) {

                    if(stopPeer==null&&active==peer&&nativeStarted&&!nativeFinalized&&!Bridge.sUsb&&!nativeWired&&result==CarPlayReturn.NOT_FOUND) {
                        ladder=true;stopPeer=peer;stopWhy=why;stopGen=token;stopTry=1L;stopAt=System.nanoTime();
                        stopArmed=true;stopReregistered=false;stopFallbackSent=false;
                    } else if(stopPeer==null&&active==peer&&nativeStarted&&!nativeFinalized&&!Bridge.sUsb&&!nativeWired&&rc==RET_NOT_INITIALIZED) {
                        stopDipo=true;stopPeer=peer;stopWhy=why;stopGen=token;stopTry=1L;stopAt=System.nanoTime();
                        stopArmed=false;stopReregistered=false;stopFallbackSent=true;
                    } else disconnectRequested=false;
                }
            }
            log("native disconnect reported error; no end submitted");
        }
        stopLine(1,rc,why);
        if(stopDipo) {
            int sret=stopDipoFallback();
            stopLine(4,sret,why);
            if(sret==0) {
                postDelayed(13,peer,STOP_DEADLINE_MS);
            } else {
                synchronized(this) {
                    if(stopPeer==peer&&validLocked(token)) { disconnectRequested=false;stopClearLocked(); }
                }
            }
            return;
        }
        if(!ladder)return;
        
        postDelayed(11,peer,STOP_RETRY_MS);
        postDelayed(14,peer,STOP_REREGISTER_MS);
        postDelayed(11,peer,STOP_LAST_RETRY_MS);
        postDelayed(13,peer,STOP_DEADLINE_MS);
    }
    /** CarPlayReturn as a number: 0 OK, the wrapper's own value otherwise, -1 none. getValue only off the OK path. */
    static int code(CarPlayReturn result) {
        if(result==null)return -1;
        if(result==CarPlayReturn.OK)return 0;
        try { return result.getValue(); } catch(Throwable error) { return -1; }
    }
    /** Holds the monitor. The ladder of this peer and generation, while its session still lives. */
    boolean stopLiveLocked(long token,Peer peer) {
        return validLocked(token)&&stopPeer!=null&&stopPeer==peer&&stopGen==token&&active==peer&&!nativeFinalized&&disconnectRequested;
    }
    void stopClearLocked() { stopPeer=null;stopGen=0L;stopTry=0L;stopAt=0L;stopArmed=false;stopReregistered=false;stopFallbackSent=false; }
    /** A generation bump (created, connect) or a stop made the ladder's work stale: one line, then nothing. */
    void stopDropped() {
        boolean had;
        synchronized(this) { had=stopPeer!=null; }
        if(!had)return;
        stopLine(7,-1);
        synchronized(this) { stopClearLocked(); }
    }
     
    void stopReregister(long token,Peer peer) {
        boolean go;
        synchronized(this) {
            go=stopLiveLocked(token,peer)&&stopArmed&&!stopReregistered;
            if(go)stopReregistered=true;
        }
        if(go)stopLine(2,reregister());
    }
    /** The stock public CarPlayService.reregisterBonjourRecord(), the call stock itself makes after a failed connect
     * and a Bonjour crash. By name, so the private signature stub jar (and its pin) stays as it is. */
    int reregister() {
        try {
            Object result=service.getClass().getMethod("reregisterBonjourRecord").invoke(service);
            return code((CarPlayReturn)result);
        } catch(Throwable error) { return -1; }
    }
     
    int stopDipoFallback() {
        try {
            Class<?> type=Class.forName("com.daudio.app.dipo.service.DipoService");
            Object dipo=read(type,"at",null);
            if(dipo==null)return -1;
            type.getMethod("b",Integer.TYPE,Long.TYPE).invoke(dipo,Integer.valueOf(STOP_DIPO_MSG),Long.valueOf(0L));
            return 0;
        } catch(Throwable error) { return -1; }
    }
    /** Operation 11: the same native disconnect once more, at most STOP_TRIES in all, only while the last answer was
     * NOT_FOUND (stopArmed). Any other answer ends the retries; transitioning to NOT_INITIALIZED invokes stock STOP_DIPO once. */
    void stopRetry(long token,Peer peer) throws Exception {
        synchronized(this) {
            if(!stopLiveLocked(token,peer)||!stopArmed||stopTry>=STOP_TRIES)return;
            stopTry+=1L;
        }
        CarPlayReturn result=service.disconnectCarPlay();
        int rc=code(result);
        boolean still,stopDipo=false;
        synchronized(this) {
            still=stopLiveLocked(token,peer);
            if(still&&result!=CarPlayReturn.NOT_FOUND) {
                stopArmed=false;
                if(rc==RET_NOT_INITIALIZED&&!stopFallbackSent&&nativeStarted&&!Bridge.sUsb&&!nativeWired) {
                    stopFallbackSent=true;
                    stopDipo=true;
                }
            }
        }
        if(!still) { stopLine(7,rc);synchronized(this) { if(stopPeer==peer)stopClearLocked(); }return; }
        stopLine(3,rc);
        if(stopDipo) {
            int sret=stopDipoFallback();
            stopLine(4,sret);
            if(sret!=0) {
                synchronized(this) {
                    if(stopPeer==peer&&validLocked(token)) { disconnectRequested=false;stopClearLocked(); }
                }
            }
        }
    }
    /** Operation 13: no real end by STOP_DEADLINE_MS. No END: a later tap may start a new ladder. */
    void stopDeadline(long token,Peer peer) {
        boolean gave;
        synchronized(this) {
            gave=validLocked(token)&&stopPeer!=null&&stopPeer==peer&&stopGen==token&&!nativeFinalized;
        }
        if(!gave)return;
        stopLine(6,-1);
        synchronized(this) {
            if(stopPeer==peer&&validLocked(token)) { disconnectRequested=false;stopClearLocked(); }
        }
    }
    static int clamp(long value,long low,long high) { return (int)(value<low?low:value>high?high:value); }
    static int ms(long now,long at,long high) { return at<=0L?-1:clamp((now-at)/1000000L,0L,high); }
    /** cpstop v=2: numbers only, read under the monitor and formatted outside it, only while logging is on.
     * op 1 native disconnect, 2 Bonjour re-register, 3 retry, 4 stock STOP_DIPO fallback on RET_NOT_INITIALIZED,
     * 5 real finalize, 6 gave up, 7 dropped, 8 repeat. why is one of WHY_*. */
    void stopLine(int op,int ret) { stopLine(op,ret,stopWhy); }
    void stopLine(int op,int ret,int why) {
        if(!logOn())return;
        try {
            long now=System.nanoTime();int seq,gen,sgen,tries,ctl,cev,cage,live,age,stop;
            synchronized(this) {
                gen=clamp(generation,0L,99999999L);sgen=stopPeer==null?0:clamp(stopGen,0L,99999999L);tries=clamp(stopTry,0L,3L);
                ctl=ctlSeen?clamp(controllers.size(),0L,15L):-1;cev=clamp(ctlEvent,0L,3L);cage=ctlSeen?ms(now,ctlAt,999999L):-1;
                live=nativeStarted&&!nativeFinalized&&active!=null&&(stopPeer==null||active==stopPeer)?1:0;
                age=nativeStarted&&!nativeFinalized?ms(now,startedAt,99999999L):-1;
                stop=stopPeer==null?-1:ms(now,stopAt,999999L);
                stopSequence=stopSequence<1L||stopSequence>=99999999L?1L:stopSequence+1L;
                seq=clamp(stopSequence,1L,99999999L);
            }
            int comp=(Bridge.sSession?4:0)+(Bridge.sCpClient||Bridge.sCpConnected?5:0);
            Log.i(TAG,"cpstop v=2 seq="+seq+" op="+op+" gen="+gen+" sgen="+sgen+" try="+tries+" ret="+clamp(ret,-1L,20L)
                    +" ctl="+ctl+" cev="+cev+" cage="+cage+" comp="+comp+" live="+live+" age="+age+" stop="+stop+" why="+why);
        } catch(Throwable error) { }
    }
    /** Async notification from DanpungTheme when pre-SETUP 0x4301 fails or health guard trips.
     * Posts directly to worker without taking Owner's monitor (preserves Owner -> DanpungTheme -> Worker -> CpLayoutDiag). */
    public static void onThemeBootstrapFailed(boolean guardTripped) {
        DanpungProjectionOwner value=current;
        if(value==null)return;
        Handler h=value.worker;
        if(h==null)return;
        h.post(new Work(value,0L,guardTripped?OP_THEME_GUARD_TRIPPED:OP_THEME_BOOTSTRAP_FAIL,null,0));
    }
    void detachHalfOpenThemeBootstrap(boolean guardTripped) {
        boolean detach=false;
        long nowNs=monoNs();
        synchronized(this) {
            if(!closing&&!Bridge.sUsb&&!nativeWired&&!createdSeen&&!nativeStarted
                    &&!Bridge.sCpClient&&!Bridge.sCpWireless&&Bridge.sSession) {
                long ageNs=attachAt==0L?THEME_FAIL_DETACH_MIN_AGE_NS:(nowNs-attachAt);
                if(guardTripped||(!btAttachPending&&(attachAt==0L||ageNs>=THEME_FAIL_DETACH_MIN_AGE_NS))) {
                    attachEnded=true;
                    Bridge.sSession=false;
                    detach=true;
                }
            }
        }
        if(detach) {
            sendDetach();
            log(guardTripped?"cp theme guard tripped; detached half-open comp4 iap2"
                    :"cp theme bootstrap failed; detached half-open comp4 iap2");
        }
    }
    void run(long token,int operation,Peer peer,int why) {
        try {
            if(operation==5) { unregister();return; }
            if(operation==4) { register();return; }
            if(operation==OP_RETURN_SPP) {
                Object ticket;
                synchronized(this) { ticket=returnToken; }
                tryReturnSpp(peer,ticket);
                return;
            }
            if(operation==OP_END_RETRY) { reconcileOwedEnds(token);return; }
            if(operation==OP_RECHECK_FINALIZE) { recheckAmbiguousFinalize(token,true);return; }
            if(operation==OP_THEME_BOOTSTRAP_FAIL||operation==OP_THEME_GUARD_TRIPPED) {
                detachHalfOpenThemeBootstrap(operation==OP_THEME_GUARD_TRIPPED);
                return;
            }
            if(operation==0||operation==6)recheckAmbiguousFinalize(token,false);
            if(hasOwedEnds()) {
                try { if(register())drainOwedEnds(operation==6); }
                catch(Exception error) { scheduleOwedEndRetry(); }
            }
            if(operation==15) { if(alive())cancelExpire(token,peer);return; }
            if(operation==1) {
                try {
                    if(!valid(token))return;
                    if(!register()) { quiet(token,"run silent register");return; }
                    connect(token,peer);
                } finally {
                    revokePendingByPeer(peer);
                }
                return;
            }
            if(!valid(token))return;
            if(operation==18) { abortUnsolicitedAa(token,why);return; }
            if(!register()) { quiet(token,"run silent register");return; }
            if(operation==0||operation==6) {
                retryDetails();
                publish(token,operation==6);
            }
            else if(operation==2||operation==3)disconnect(token,peer,why);
            else if(operation==7)expire(token,peer);
            else if(operation>=8&&operation<=10)resume(token,peer,operation);
            else if(operation==11)stopRetry(token,peer);
            else if(operation==13)stopDeadline(token,peer);
            else if(operation==14)stopReregister(token,peer);
            else if(operation==16)endWired(why);
            else if(operation==17)detachExplicit();
        } catch(Exception error) { log("operation unavailable; no synthetic completion"); }
    }
    void stop() {
        PanelLifecycle listener=panelLifecycle;
        if(listener!=null) {
            panelLifecycle=null;
            listener.cancel();
            try { service.getApplication().unregisterActivityLifecycleCallbacks(listener); }
            catch(Throwable unavailable) { log("panel lifecycle removal unavailable"); }
        }
        if(current==this)stopAppearanceWatch(null);
        resetCallStateCache();
        synchronized(this) {
            if(closing)return;
            cancelRouteLocked();
            cancelScreenLocked();
            closing=true;generation++;clearFreshBondLocked();
            panelChanged();
            if(pendingAttempt!=null)pendingAttempt.state=ATTEMPT_REVOKED;
            if(activeAttempt!=null)activeAttempt.state=ATTEMPT_REVOKED;
            if(deferredAttempt!=null)deferredAttempt.state=ATTEMPT_REVOKED;
            pendingAttempt=null;activeAttempt=null;deferredAttempt=null;
            explicitConnect=null;connectRequest=null;handshake=null;pendingHandshake=null;cancelTarget=null;blockedEnded=null;
            fallback=null;held=null;
            retiring.clear();owedEnds.clear();syncPendingEndLocked();
            endRetryScheduled=false;currentEndRetryArmed=false;currentEndTries=0L;
            readyPosted=false;status3Attempted=false;status3Confirmed=false;confirmedBindGen=-1L;
            createdAtNs=0L;sessionOriginUser=-1;pendingOriginUser=-1;failedFinalizeOwed=false;wiredGen=-1L;
            retiredDuringGen=-1L;retiredDuringAtNs=0L;
            ambiguousFinalizeGen=-1L;ambiguousRecheckTries=0L;ambiguousRecheckArmed=false;
            pendingAmbiguousFinalizeGen=-1L;unattributedStatusEndGen=-1L;activeEndAttributed=false;
            queueToken=new Object();
            stopClearLocked();
        }
        post(5,null);
    }
    void unregister() {
        try { if(receiverRegistered)service.unregisterReceiver(bonds); }
        catch(Exception error) { log("receiver removal unavailable"); }
        receiverRegistered=false;
    }
    static final class BondReceiver extends BroadcastReceiver {
        final DanpungProjectionOwner owner;
        BondReceiver(DanpungProjectionOwner owner) { this.owner=owner; }
        @Override public void onReceive(Context context,Intent intent) {
            if(intent==null||!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction()))return;
            BluetoothDevice device=(BluetoothDevice)intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if(device==null)return;
            String address=normal(device.getAddress());
            int state=intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE,-1);
            int previous=intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,-1);
            Peer peer=null;
            boolean fresh=state==BluetoothDevice.BOND_BONDED&&previous==BluetoothDevice.BOND_BONDING;
            int user=-1;
            if(fresh)try { user=owner.user(); } catch(Exception error) { user=-1; }
            boolean armed=false,rebootstrap=false;
            synchronized(owner) {
                if(!owner.alive())return;
                if(state==BluetoothDevice.BOND_NONE) {
                    if(owner.freshBondAddr!=null&&same(owner.freshBondAddr,address))owner.clearFreshBondLocked();
                    owner.deleted.put(address,Boolean.TRUE);
                    if(owner.pendingAttempt!=null&&same(owner.pendingAttempt.peer.address,address)) {
                        owner.pendingAttempt.state=ATTEMPT_REVOKED;owner.pendingAttempt=null;owner.connectRequest=null;
                    }
                    if(owner.deferredAttempt!=null&&same(owner.deferredAttempt.peer.address,address)) {
                        owner.deferredAttempt.state=ATTEMPT_REVOKED;owner.deferredAttempt=null;
                    }
                    if(owner.active!=null&&same(owner.active.address,address))peer=owner.active;
                    else if(owner.explicitConnect!=null&&same(owner.explicitConnect.address,address))peer=owner.explicitConnect;
                } else if(state==BluetoothDevice.BOND_BONDED&&previous==BluetoothDevice.BOND_BONDING) {
                    owner.deleted.remove(address);
                    if(owner.blockedEnded!=null&&same(owner.blockedEnded.address,address))owner.blockedEnded=null;
                    java.util.Iterator<String> keys=owner.blocked.keySet().iterator();
                    while(keys.hasNext())if(keys.next().endsWith(":"+address))keys.remove();
                    java.util.Iterator<Peer> peers=owner.known.values().iterator();
                    while(peers.hasNext())if(same(peers.next().address,address))peers.remove();
                    // Only a pairing the user completes now arms the one-shot AA takeover; a background
                    // reconnect of an already bonded phone never reaches BOND_BONDING.
                    owner.clearFreshBondLocked();
                    if(user>=0&&BluetoothAdapter.checkBluetoothAddress(address)) {
                        owner.freshBondAddr=address;owner.freshBondUser=user;owner.freshBondAtNs=monoNs();armed=true;
                    }
                    // The Apple-gated BTCM connect (BtListener/onBtcmReady -> scheduleSppConnect) can reach allowAuto
                    // before this broadcast: refused as deleted, unpaired or blocked during AA, and nothing retries it.
                    // Re-enter the same SPP bootstrap once; scheduleSppConnect rechecks allowAuto and the Bridge flags.
                    long refusedAge=monoNs()-owner.refusedAutoAtNs;
                    if(same(owner.refusedAutoAddr,address)) {
                        rebootstrap=refusedAge>=0L&&refusedAge<=REFUSED_REBOOTSTRAP_NS;
                        owner.refusedAutoAddr=null;owner.refusedAutoAtNs=0L;
                    }
                }
            }
            if(armed)log("cp fresh bond armed");
            if(rebootstrap)try { Bridge.scheduleSppConnect(device.getAddress()); }
            catch(Throwable error) { log("automatic peer unavailable"); }
            if(peer!=null)owner.postStop(2,peer,WHY_UNPAIRED);
        }
    }
     
    public static boolean cpAllowAutoEnterInit(Object dipoService) {
        if(!Bridge.sUsb)try { kr.danpung.cpc.DanpungTheme.noteWirelessBootstrap(); } catch(Throwable error) { }
        return AutoCarPlay.allowAutoEnterInit(dipoService);
    }
    public static boolean cpAllowAutoPlayInit(Object dipoService) { return AutoCarPlay.allowAutoPlayInit(dipoService); }
    public static boolean cpHoldReconnectScreen(Object svc) { return AutoCarPlay.holdInitial(svc,true); }
    public static boolean cpHoldReconnectAudio(Object svc) { return AutoCarPlay.holdInitial(svc,false); }
    static final Object APPEARANCE_LOCK=new Object();
    static volatile java.lang.ref.WeakReference<Object> initialNightModeService;
    static java.lang.ref.WeakReference<Object> initialNightModePreArmed;
    static void clearInitialNightMode() {
        synchronized(APPEARANCE_LOCK) {
            initialNightModeService=null;
            initialNightModePreArmed=null;
        }
    }
    static void clearInitialNightModeForEnd(ThemeNegEnd end) {
        synchronized(APPEARANCE_LOCK) {
            if(themeEndCurrent(end))clearInitialNightMode();
        }
    }
    static void clearInitialNightModePreArmed(Object dipoService) {
        if(dipoService==null)return;
        synchronized(APPEARANCE_LOCK) {
            java.lang.ref.WeakReference<Object> pre=initialNightModePreArmed;
            if(pre!=null&&pre.get()==dipoService)initialNightModePreArmed=null;
        }
    }
    /** Called in DipoService.W(I)V right before registerVideoSetupListener() so the
     * synchronous onDimChanged() inside W(I)V bypasses stock's stale hJ duplicate SKIP once. */
    public static void cpPrepareInitialNightMode(Object dipoService) {
        if(dipoService==null)return;
        java.lang.ref.WeakReference<Object> ref=new java.lang.ref.WeakReference<Object>(dipoService);
        boolean needFallback=false;
        long seq=0L;
        synchronized(APPEARANCE_LOCK) {
            initialNightModeService=ref;
            initialNightModePreArmed=ref;
            seq=cpCarNightSeq;
            if(cpCarNightService==null||cpCarNightService.get()!=dipoService||cpCarNight<0)needFallback=true;
        }
        if(needFallback) {
            int[] probe=readVehicleDim();
            if(probe[0]==0||probe[0]==1) {
                boolean seeded=false;
                synchronized(APPEARANCE_LOCK) {
                    boolean sameSvc=cpCarNightService!=null&&cpCarNightService.get()==dipoService;
                    if(cpCarNightSeq==seq&&(!sameSvc||cpCarNight<0)) {
                        cpCarNight=probe[0];
                        cpCarNightSeq++;
                        cpCarNightService=ref;
                        seeded=true;
                    }
                }
                if(seeded) {
                    int[] r=appearance(probe[0],sysProp(PROP_APPEARANCE),sysProp(PROP_APPEARANCE_SET));
                    if(r!=null)emitCpDim(4,probe[1],probe[2],probe[0],r[0],r[2],r[1],0);
                }
            }
        }
    }
    static void armInitialNightModeOnActivated(Object dipoService) {
        if(dipoService==null)return;
        synchronized(APPEARANCE_LOCK) {
            java.lang.ref.WeakReference<Object> pre=initialNightModePreArmed;
            if(pre!=null&&pre.get()==dipoService) {
                initialNightModePreArmed=null;
                return;
            }
            initialNightModeService=new java.lang.ref.WeakReference<Object>(dipoService);
            initialNightModePreArmed=null;
        }
    }
    /** Returns true at most once per CarPlay session activation for the matching DipoService so
     * DipoService.setNightMode() sends initial day/night state even when stock hJ already matches. */
    public static boolean consumeInitialNightMode(Object service) {
        if(service==null)return false;
        java.lang.ref.WeakReference<Object> cur=initialNightModeService;
        if(cur==null||cur.get()!=service)return false;
        synchronized(APPEARANCE_LOCK) {
            java.lang.ref.WeakReference<Object> locked=initialNightModeService;
            if(locked==null||locked.get()!=service)return false;
            initialNightModeService=null;
            return true;
        }
    }
    public static void cpAutoActivated(Object dipoService,int transport) {
        AutoCarPlay.onActivated(dipoService,transport);
        panelChanged();
    }
    public static void cpAutoFinalized(Object dipoService) {
        if(dipoService==null)return;
        stopAppearanceWatch(dipoService);
        AutoCarPlay.dipoFinalizing(dipoService);
    }
    public static void cpAutoScreenEnabled(Object dipoService) {
        AutoCarPlay.onScreenEnabled(dipoService);
        panelChanged();
    }

    static final String PROP_APPEARANCE="persist.danpung.cp.appearance";
    static final String PROP_APPEARANCE_SET="sys.danpung.cpappear.set";
    static final String PROP_APPEARANCE_DIAG="sys.danpung.cpappear";
    /** Private comparison profile (kr.danpung.cpc.CpAppearance.MAP_DIAG_PROP). */
    static final String PROP_MAP_DIAG="sys.danpung.cpmap.diag";
    static java.lang.reflect.Method uiSyncKickMethod,nightSignalMethod,mapDiagMethod;
    /** After a day/night push the native session resolver holds the new value: wake the 7135 center DDP sender now
     * instead of waiting for its poll or the phone's next packet. Missing bridge classes are a no-op. */
    static void kickUiSync() {
        try {
            java.lang.reflect.Method signal=nightSignalMethod;
            if(signal==null) {
                signal=Class.forName("kr.danpung.cpc.CpAppearance").getMethod("usesNightSignal");
                nightSignalMethod=signal;
            }
            if(Boolean.TRUE.equals(signal.invoke(null)))return;
            java.lang.reflect.Method m=uiSyncKickMethod;
            if(m==null) {
                m=Class.forName("kr.danpung.dnative.DCarPlayBridge").getMethod("uiSyncKick");
                uiSyncKickMethod=m;
            }
            m.invoke(null);
        } catch(Throwable unavailable) { }
    }
    /** cptheme_neg prof= uses the DCP2 selector. Profiles 5 and 6 span all three modes. */
    static int mapDiagProfile() {
        String v=sysProp(PROP_MAP_DIAG).trim();
        try {
            java.lang.reflect.Method m=mapDiagMethod;
            if(m==null) {
                m=Class.forName("kr.danpung.cpc.CpAppearance").getMethod("mapDiagProfile",String.class,String.class);
                mapDiagMethod=m;
            }
            Object profile=m.invoke(null,v,sysProp(PROP_APPEARANCE_SET));
            if(profile instanceof Integer)return ((Integer)profile).intValue();
        } catch(Throwable unavailable) { }
        // Legacy installations and stand-alone owners have no climate policy helper.
        if("r".equals(v))return 1;
        if("m0".equals(v))return 2;
        if("m2".equals(v))return 3;
        if("da".equals(v))return 4;
        return 0;
    }
    /** cptheme_neg prof= records the Java setting at onSessionStarted. The applied S2 profile is
     * cpinfo_appear prof=, latched separately by libDCarPlay.so. The end record reports the same
     * Java value for its own generation even if sys.danpung.cpmap.diag changed in the meantime. */
    static final class ThemeNegProf {
        private long gen=-1L;
        private int prof;
        synchronized int start(long sessGen,int current) {
            if(sessGen==0L)return current;
            gen=sessGen;
            prof=current;
            return current;
        }
        synchronized int of(long sessGen,int current) {
            if(sessGen!=0L&&sessGen==gen)return prof;
            return current;
        }
    }
    static final ThemeNegProf THEME_NEG_PROF=new ThemeNegProf();
    static final class ThemeNegEnd {
        final long generation;
        final int profile;
        final DanpungProjectionOwner owner;
        final Object epoch;
        ThemeNegEnd(DanpungProjectionOwner owner,long generation,int profile) {
            this.owner=owner;
            this.epoch=owner==null?ownerlessThemeEpoch:owner.themeEpoch;
            this.generation=generation;
            this.profile=profile;
        }
    }
    /** Capture under the owner monitor, before a new session can replace the profile latch. */
    ThemeNegEnd snapshotThemeNegEndLocked() {
        return new ThemeNegEnd(this,generation,THEME_NEG_PROF.of(generation,mapDiagProfile()));
    }
    static final long APPEARANCE_POLL_MS=1000L;
    /** The declared type of DipoService's night-mode sender (fH on V039, fI on V040). */
    static final String NIGHT_SENDER="com.daudio.app.dipo.e.b";
    /** The car's own value at the last DipoService.setNightMode: -1 unknown, 0 day, 1 night. */
    static volatile int cpCarNight=-1;
    /** Monotonic generation incremented under APPEARANCE_LOCK on every cpCarNight update/clear. */
    static long cpCarNightSeq;
    static final ThreadLocal<Long> pushExpectedCarNightSeq=new ThreadLocal<Long>();
    static volatile int appearancePushes;
    static volatile java.lang.reflect.Method appearanceResolve;
    static volatile java.lang.reflect.Method appearanceManagesAutoMethod;
    static java.lang.ref.WeakReference<Object> cpCarNightService;
    static AppearanceWatch appearanceWatch;
    static java.lang.ref.WeakReference<Object> pendingAppearanceActivation;
    static int cpDimSeq;
    static int cpThemeNegSeq;
    /** Host test seam for IVideoSetupService fallback: returns {raw (-1|0|1), dim (-1..255), illum (-1..1)}. */
    interface VehicleDimProbe {
        int[] read();
    }
    static volatile VehicleDimProbe testVehicleDimProbe;
    static volatile java.io.File testThemeFilesDir;
    private static final int[] DIM_DAY_NIGHT = {1, 0};

    private static synchronized int nextCpDimSeq() {
        if(cpDimSeq>=999999)cpDimSeq=0;
        cpDimSeq++;
        return cpDimSeq;
    }
    private static synchronized int nextCpThemeNegSeq() {
        if(cpThemeNegSeq>=999999)cpThemeNegSeq=0;
        cpThemeNegSeq++;
        return cpThemeNegSeq;
    }
    private static int clampInt(int value,int lo,int hi) {
        if(value<lo)return lo;
        if(value>hi)return hi;
        return value;
    }
    /** Direct IVideoSetupService fallback matching CarPlayPolicy.vehicleNight(): returns {raw, dim, illum}. */
    static int[] readVehicleDim() {
        VehicleDimProbe probe=testVehicleDimProbe;
        if(probe!=null) {
            try {
                int[] v=probe.read();
                if(v!=null&&v.length==3) {
                    int raw=(v[0]==0||v[0]==1)?v[0]:-1;
                    return new int[]{raw,clampInt(v[1],-1,255),clampInt(v[2],-1,1)};
                }
            } catch(Throwable ignored) { }
            return new int[]{-1,-1,-1};
        }
        try {
            String name=(String)Class.forName("com.hkmc.Service").getField("VIDEOSETUP_SERVICE").get(null);
            Object binder=Class.forName("android.os.ServiceManager").getMethod("getService",String.class)
                    .invoke(null,name);
            if(binder==null)return new int[]{-1,-1,-1};
            Class<?> api=Class.forName("com.hkmc.setup.IVideoSetupService");
            Object service=Class.forName("com.hkmc.setup.IVideoSetupService$Stub")
                    .getMethod("asInterface",Class.forName("android.os.IBinder")).invoke(null,binder);
            int dim=((Integer)api.getMethod("getDim").invoke(service)).intValue();
            int safeDim=(dim>=0&&dim<=255)?dim:-1;
            if(dim==1||dim==2)return new int[]{dim-1,safeDim,-1};
            if(dim!=0&&dim!=3)return new int[]{-1,safeDim,-1};
            int illum=Boolean.TRUE.equals(api.getMethod("getIlluminateStatus").invoke(service))?1:0;
            return new int[]{DIM_DAY_NIGHT[illum],safeDim,illum};
        } catch(Throwable unavailable) {
            return new int[]{-1,-1,-1};
        }
    }
    static void emitCpDim(int src,int dim,int illum,int raw,int pol,int set,int eff,int skip) {
        try {
            Log.i(TAG,"cpdim v=1 seq="+nextCpDimSeq()+" src="+clampInt(src,1,4)
                    +" dim="+clampInt(dim,-1,255)+" illum="+clampInt(illum,-1,1)
                    +" raw="+clampInt(raw,-1,1)+" pol="+clampInt(pol,0,2)
                    +" set="+clampInt(set,0,2)+" eff="+clampInt(eff,-1,1)
                    +" skip="+(skip!=0?1:0));
        } catch(Throwable ignored) { }
    }
    /** Snapshot one bounded record. Rust also validates the sender's actual reply. */
    private static long themeRecord(java.io.File file,int op,long now) {
        if(file==null||!file.isFile())return -1;
        java.io.FileInputStream in=null;
        byte[] buf=null;
        try {
            long len=file.length();
            if(len<=0L||len>(op==40?512L:256L))return -1;
            buf=new byte[(int)len];
            in=new java.io.FileInputStream(file);
            int off=0;
            while(off<buf.length) {
                int n=in.read(buf,off,buf.length-off);
                if(n<=0)return -1;
                off=(int)((long)off+n);
            }
            if(in.read()!=-1)return -1;
            return WirelessPolicy.themeRecord(op,buf,2,now);
        } catch(Throwable ignored) {
            return -1;
        } finally {
            if(buf!=null)java.util.Arrays.fill(buf,(byte)0);
            if(in!=null)try { in.close(); } catch(Throwable ignored) { }
        }
    }
    static void emitThemeNeg(Object svcObj,long sessGen) {
        emitThemeNeg(svcObj,sessGen,THEME_NEG_PROF.of(sessGen,mapDiagProfile()));
    }
    static void emitThemeNeg(Object svcObj,long sessGen,int profile) {
        try {
            java.io.File dir=testThemeFilesDir;
            if(dir==null&&svcObj instanceof Context) {
                try { dir=((Context)svcObj).getFilesDir(); } catch(Throwable ignored) { }
            }
            if(dir==null)dir=new java.io.File("/data/data/com.daudio.app.dipo/files");
            int gate=0,rx4300=0,tx4301=0,asset=0,setupOf=0,setupEn=0,reqTags=0;
            boolean replyValid=false;
            if(dir!=null&&dir.isDirectory()) {
                if(new java.io.File(dir,"danpung-theme.ready").isFile())reqTags|=1;
                java.io.File replyFile=new java.io.File(dir,"danpung-theme.reply");
                if(replyFile.isFile()) {
                    reqTags|=2;
                    replyValid=themeRecord(replyFile,40,0)==1;
                }
                java.io.File gateFile=new java.io.File(dir,"danpung-theme.gate");
                if(gateFile.isFile()) {
                    reqTags|=4;
                    try {
                        if(themeRecord(gateFile,41,android.os.SystemClock.uptimeMillis()/1000L)==1)gate=1;
                    } catch(Throwable ignored) { }
                }
                long req=themeRecord(new java.io.File(dir,"danpung-theme.req"),42,0);
                if(req>=0) {
                    reqTags|=8|((int)(req>>>32)<<8);
                    rx4300=(int)(req&65535L);
                    tx4301=(int)((req>>>16)&65535L);
                }
                if(tx4301>0&&replyValid)asset=1;
                int setup=(int)themeRecord(new java.io.File(dir,"danpung-cpc.setup"),43,0);
                if(setup>=0) {
                    reqTags|=16;
                    setupOf=setup&15;
                    setupEn=setup>>>4;
                }
                if(new java.io.File(dir,"cpc-airplay").isFile())reqTags|=32;
                if(new java.io.File(dir,"danpung-theme.appearance").isFile())reqTags|=64;
                if(new java.io.File(dir,"danpung-theme.latch").isFile())reqTags|=128;
            }
            Log.i(TAG,"cptheme_neg v=1 seq="+nextCpThemeNegSeq()
                    +" prof="+profile
                    +" sess="+clamp(sessGen,0L,99999999L)
                    +" gate="+gate+" rx4300="+rx4300+" req_tags="+reqTags
                    +" tx4301="+tx4301+" asset="+asset+" setup_of="+setupOf+" setup_en="+setupEn);
        } catch(Throwable ignored) { }
    }
    /** Automatic day/night in S1/S2 or in a bound signal-only S0 session. */
    static boolean appearanceManagesAuto() {
        try {
            java.lang.reflect.Method m=appearanceManagesAutoMethod;
            if(m==null) {
                m=Class.forName("kr.danpung.cpc.CpAppearance").getMethod("managesAuto");
                appearanceManagesAutoMethod=m;
            }
            Object r=m.invoke(null);
            if(Boolean.TRUE.equals(r))return true;
        } catch(Throwable unavailable) { }
        return false;
    }

    /** {policy, effective night, setting, test phase} from CpAppearance, with the older three fields accepted. */
    static int[] appearance(int carNight,String policyRaw,String overrideRaw) {
        try {
            java.lang.reflect.Method m=appearanceResolve;
            if(m==null) {
                m=Class.forName("kr.danpung.cpc.CpAppearance").getMethod("resolve",Integer.TYPE,String.class,String.class);
                appearanceResolve=m;
            }
            Object r=m.invoke(null,Integer.valueOf(carNight),policyRaw,overrideRaw);
            if(r instanceof int[]&&(((int[])r).length==3||((int[])r).length==4))return (int[])r;
        } catch(Throwable unavailable) { }
        return null;
    }
    static int testPhase(int[] resolved) {
        return resolved!=null&&resolved.length==4?resolved[3]:-1;
    }
    /** Runs in DipoService.setNightMode(Z) and its static twin before stock's duplicate check: the car's value becomes
     * the cp_appearance one (light day, dark night, auto the car's). Any failure keeps the car's value, wired included. */
    public static boolean cpAppearanceNight(Object dipoService,boolean night) {
        try {
            int car=night?1:0;
            boolean changed=false;
            Long expectedPushSeq=pushExpectedCarNightSeq.get();
            synchronized(APPEARANCE_LOCK) {
                if(appearanceWatch==null||appearanceWatch.service.get()==dipoService||
                        (initialNightModePreArmed!=null&&initialNightModePreArmed.get()==dipoService)) {
                    boolean sameService=cpCarNightService!=null&&cpCarNightService.get()==dipoService;
                    if(expectedPushSeq!=null) {
                        if(cpCarNightSeq!=expectedPushSeq.longValue()&&sameService&&cpCarNight>=0) {
                            // A newer onDimChanged callback landed before our re-entrant setNightMode echo: preserve it.
                            car=cpCarNight;
                        } else if(!sameService||cpCarNight<0) {
                            cpCarNight=car;
                            cpCarNightSeq++;
                            if(!sameService)cpCarNightService=new java.lang.ref.WeakReference<Object>(dipoService);
                        }
                    } else {
                        changed=sameService&&cpCarNight>=0&&cpCarNight!=car;
                        cpCarNight=car;
                        cpCarNightSeq++;
                        if(!sameService)cpCarNightService=new java.lang.ref.WeakReference<Object>(dipoService);
                    }
                }
            }
            int[] r=appearance(car,sysProp(PROP_APPEARANCE),sysProp(PROP_APPEARANCE_SET));
            // An actual day/night edge republishes the source bit. Only a change queues, so re-entry never loops.
            boolean queued=false;
            if(changed&&r!=null&&r[0]==0&&testPhase(r)<0&&appearanceManagesAuto()) {
                queueAutoAppearancePush(dipoService);
                queued=true;
            }
            if(r!=null) {
                int skip=(r[0]==0&&!changed&&!queued)?1:0;
                emitCpDim(1,-1,-1,car,r[0],r[2],r[1],skip);
                if(r[1]==0)return false;
                if(r[1]==1)return true;
            }
        } catch(Throwable unavailable) { }
        return night;
    }
    static void queueAutoAppearancePush(Object dipoService) {
        synchronized(APPEARANCE_LOCK) {
            AppearanceWatch w=appearanceWatch;
            if(w!=null&&w.service.get()==dipoService&&appearanceLive(w))w.queuePushLocked();
        }
    }
    /** A watcher belongs to its DipoService until that service finalizes, is replaced, or the owner stops. */
    static void startAppearanceWatchLocked(Object dipoService,String policy,String override) {
        AppearanceWatch old=appearanceWatch;
        if(old!=null&&old.service.get()==dipoService)return;
        if(cpCarNightService==null||cpCarNightService.get()!=dipoService) {
            cpCarNight=-1;
            cpCarNightSeq++;
        }
        AppearanceWatch w=new AppearanceWatch(dipoService,policy,override);
        appearanceWatch=w;
        if(old!=null)old.interrupt();
        try { w.start(); } catch(Throwable error) { appearanceWatchExited(w); }
    }
    /** Only a full owner stop can retire a watcher without its DipoService identity. */
    static void stopAppearanceWatch(Object svc) {
        AppearanceWatch w;
        synchronized(APPEARANCE_LOCK) {
            if(svc==null||(pendingAppearanceActivation!=null&&pendingAppearanceActivation.get()==svc))
                pendingAppearanceActivation=null;
            if(svc==null||(initialNightModeService!=null&&initialNightModeService.get()==svc))
                initialNightModeService=null;
            if(svc==null||(initialNightModePreArmed!=null&&initialNightModePreArmed.get()==svc))
                initialNightModePreArmed=null;
            if(svc==null||(cpCarNightService!=null&&cpCarNightService.get()==svc)) {
                cpCarNight=-1;
                cpCarNightSeq++;
                cpCarNightService=null;
            }
            w=appearanceWatch;
            if(svc!=null&&w!=null&&w.service.get()!=svc)return;
            appearanceWatch=null;
        }
        if(w!=null)w.interrupt();
    }
    static void appearanceWatchExited(AppearanceWatch w) {
        synchronized(APPEARANCE_LOCK) {
            if(appearanceWatch==w)appearanceWatch=null;
        }
    }
    static boolean appearanceLive(AppearanceWatch w) {
        synchronized(APPEARANCE_LOCK) { return w!=null&&appearanceWatch==w; }
    }
    static boolean appearanceWatching() {
        synchronized(APPEARANCE_LOCK) { return appearanceWatch!=null; }
    }
    /** Polls the policy and the bench override once a second; holds the service only weakly. */
    static final class AppearanceWatch extends Thread {
        final java.lang.ref.WeakReference<Object> service;
        String policyRaw,overrideRaw;
        int lastResolved=-1,lastTest=-1;
        boolean pushQueued,initialPushNeeded;
        AppearanceWatch(Object svc,String policyRaw,String overrideRaw) {
            super("danpung-cpappear");
            service=new java.lang.ref.WeakReference<Object>(svc);
            this.policyRaw=policyRaw;this.overrideRaw=overrideRaw;
            setDaemon(true);
        }
        @Override public void run() {
            try {
                // The lock covers only memory state. Reflection and property writes run outside it so a stock
                // setNightMode caller on another thread never waits on this watcher.
                int car;
                long seq;
                int dim=-1,illum=-1;
                String policy,override;
                Object svc;
                synchronized(APPEARANCE_LOCK) {
                    if(!appearanceLive(this))return;
                    svc=service.get();
                    if(svc==null)return;
                    car=cpCarNightService!=null&&cpCarNightService.get()==svc?cpCarNight:-1;
                    seq=cpCarNightSeq;
                    policy=policyRaw;override=overrideRaw;
                }
                if(car<0) {
                    int[] probe=readVehicleDim();
                    dim=probe[1];illum=probe[2];
                    synchronized(APPEARANCE_LOCK) {
                        if(!appearanceLive(this))return;
                        boolean sameSvc=cpCarNightService!=null&&cpCarNightService.get()==svc;
                        if(cpCarNightSeq!=seq||(sameSvc&&cpCarNight>=0)) {
                            car=sameSvc?cpCarNight:-1;
                            dim=-1;illum=-1;
                        } else if(probe[0]==0||probe[0]==1) {
                            car=probe[0];
                            cpCarNight=car;
                            cpCarNightSeq++;
                            cpCarNightService=new java.lang.ref.WeakReference<Object>(svc);
                        }
                    }
                }
                int[] r=appearance(car,policy,override);
                if(r!=null) {
                    lastResolved=r[1];
                    lastTest=testPhase(r);
                    boolean queued=false;
                    // Explicit day/night, a bench override, or managed auto (including signal-only S0).
                    if(r[1]>=0&&(r[0]!=0||appearanceManagesAuto()||(override!=null&&!override.isEmpty()))) {
                        synchronized(APPEARANCE_LOCK) {
                            if(!appearanceLive(this))return;
                            initialPushNeeded=true;
                            queued=queuePushLocked();
                        }
                    }
                    if(queued)emitCpDim(2,dim,illum,car,r[0],r[2],r[1],0);
                    else emitCpDim(2,dim,illum,car,r[0],r[2],r[1],1);
                    // Published after the queued push: an observer of the diagnosis also sees the post.
                    appearanceDiag(r[0],car,r[1],r[2]);
                }
                while(appearanceLive(this)) {
                    Thread.sleep(APPEARANCE_POLL_MS);
                    if(!appearanceLive(this))return;
                    if(service.get()==null)return;
                    poll();
                }
            } catch(InterruptedException stopped) {
            } catch(Throwable unavailable) {
            } finally { appearanceWatchExited(this); }
        }
        boolean poll() {
            if("1".equals(sysProp("sys.danpung.accstop")))return false;
            String p=sysProp(PROP_APPEARANCE),o=sysProp(PROP_APPEARANCE_SET);
            int raw,previousPhase;
            long seq;
            boolean selectionChanged;
            synchronized(APPEARANCE_LOCK) {
                Object svc=service.get();
                if(!appearanceLive(this)||svc==null)return false;
                raw=cpCarNightService!=null&&cpCarNightService.get()==svc?cpCarNight:-1;
                seq=cpCarNightSeq;
                previousPhase=lastTest;
                selectionChanged=!p.equals(policyRaw)||!o.equals(overrideRaw);
            }
            // VideoSetup or the shared ten-second phase can change without a dim callback.
            // Test phase is resolved even when the car is in day mode, missing, or the saved choice is fixed.
            int[] resolved=appearanceManagesAuto()||previousPhase>=0?appearance(raw,p,o):null;
            int phase=testPhase(resolved);
            // Keep the OEM night callback from racing the theme worker's next refresh.
            // No extra polling and no binder/file work on the main thread or under the lock.
            if(phase!=previousPhase||(phase<0&&selectionChanged)) {
                try {
                    Class.forName("kr.danpung.cpc.CarPlayPolicy").getMethod("refreshAppearance").invoke(null);
                } catch(Throwable unavailable) { /* continue with the OEM sender */ }
            }
            synchronized(APPEARANCE_LOCK) {
                if(!appearanceLive(this)||service.get()==null)return false;
                // A stale day bit or a missing first callback must not hide an effective auto edge.
                boolean changed=phase!=lastTest||(phase<0&&seq==cpCarNightSeq&&resolved!=null
                        &&resolved[0]==0&&(resolved[1]==0||resolved[1]==1)&&lastResolved!=resolved[1]);
                if(!initialPushNeeded&&!changed&&(phase>=0||(p.equals(policyRaw)&&o.equals(overrideRaw)))) {
                    if(resolved!=null&&seq==cpCarNightSeq)lastResolved=resolved[1];
                    policyRaw=p;overrideRaw=o;
                    return false;
                }
                if(!queuePushLocked())return false;
                lastTest=phase;
                if(resolved!=null&&seq==cpCarNightSeq)lastResolved=resolved[1];
                policyRaw=p;overrideRaw=o;
                return true;
            }
        }
        // APPEARANCE_LOCK covers the queued flag and the non-blocking post only. A failed initial post stays
        // pending for poll(). Delivery (AppearancePush) resolves and sends outside the lock.
        boolean queuePushLocked() {
            if(!pushQueued) {
                try {
                    if(!new Handler(android.os.Looper.getMainLooper()).post(new AppearancePush(this)))return false;
                } catch(Throwable unavailable) { return false; }
                pushQueued=true;
            }
            initialPushNeeded=false;
            return true;
        }
    }
    /** "2 pid mode setting" in DiPO's files folder (hooks.c DIR) through the theme's single locked writer, by name. */
    static void publishAppearanceRecord(Object svc,int eff,int setting) {
        try {
            java.io.File dir=((Context)svc).getFilesDir();
            Class.forName("kr.danpung.cpc.DanpungTheme")
                    .getMethod("publishAppearance",java.io.File.class,Integer.TYPE,Integer.TYPE)
                    .invoke(null,dir,Integer.valueOf(eff),Integer.valueOf(setting));
        } catch(Throwable unavailable) { }
    }
    static final class AppearancePush implements Runnable {
        final AppearanceWatch watch;
        AppearancePush(AppearanceWatch watch) { this.watch=watch; }
        @Override public void run() {
            try {
                for(int pass=0;pass<3;pass++) {
                    Object svc;
                    int car;
                    long seq;
                    synchronized(APPEARANCE_LOCK) {
                        if(pass==0)watch.pushQueued=false;
                        if(!appearanceLive(watch))return;
                        svc=watch.service.get();
                        if(svc==null)return;
                        // The car can change after the worker posts this task. Resolve both inputs on delivery.
                        car=cpCarNightService!=null&&cpCarNightService.get()==svc?cpCarNight:-1;
                        seq=cpCarNightSeq;
                    }
                    int dim=-1,illum=-1;
                    if(car<0) {
                        int[] probe=readVehicleDim();
                        dim=probe[1];illum=probe[2];
                        synchronized(APPEARANCE_LOCK) {
                            if(!appearanceLive(watch))return;
                            boolean sameSvc=cpCarNightService!=null&&cpCarNightService.get()==svc;
                            if(cpCarNightSeq!=seq||(sameSvc&&cpCarNight>=0)) {
                                car=sameSvc?cpCarNight:-1;
                                seq=cpCarNightSeq;
                                dim=-1;illum=-1;
                            } else if(probe[0]==0||probe[0]==1) {
                                car=probe[0];
                                cpCarNight=car;
                                cpCarNightSeq++;
                                cpCarNightService=new java.lang.ref.WeakReference<Object>(svc);
                                seq=cpCarNightSeq;
                            }
                        }
                    }
                    // Reflection, the record file and the stock setNightMode path all run without APPEARANCE_LOCK.
                    int[] r=appearance(car,sysProp(PROP_APPEARANCE),sysProp(PROP_APPEARANCE_SET));
                    if(r==null)return;
                    boolean sent=false;
                    if(r[1]>=0) {
                        synchronized(APPEARANCE_LOCK) {
                            if(!appearanceLive(watch))return;
                            if(cpCarNightSeq!=seq) {
                                if(pass==2)watch.queuePushLocked();
                                continue;
                            }
                        }
                        publishAppearanceRecord(svc,r[1],r[2]);
                        synchronized(APPEARANCE_LOCK) {
                            if(!appearanceLive(watch))return;
                            if(cpCarNightSeq!=seq) {
                                if(pass==2)watch.queuePushLocked();
                                continue;
                            }
                        }
                        if(car>=0) {
                            int res=pushNightModeChecked(svc,car==1,r[1]==1,seq);
                            if(res<0) {
                                synchronized(APPEARANCE_LOCK) {
                                    if(!appearanceLive(watch))return;
                                    if(pass==2)watch.queuePushLocked();
                                }
                                continue;
                            }
                            if(res>0) { countAppearancePush(); sent=true; }
                            boolean raced;
                            synchronized(APPEARANCE_LOCK) {
                                raced=appearanceLive(watch)&&cpCarNightSeq!=seq;
                                if(raced&&pass==2)watch.queuePushLocked();
                            }
                            if(raced)continue;
                        } else if(pushSenderNightMode(svc,r[1]==1)) { countAppearancePush(); sent=true; }
                    }
                    synchronized(APPEARANCE_LOCK) {
                        if(!appearanceLive(watch))return;
                        // Delivery resolves again after the main-thread queue. Keep a failed test send pending
                        // for the next poll without replacing a genuine car sample with a generated phase.
                        if(!watch.pushQueued) {
                            watch.lastTest=testPhase(r);
                            // The effective sample can change while the push waits on the main thread.
                            if(cpCarNightSeq==seq)watch.lastResolved=r[1];
                            if(watch.lastTest>=0&&!sent)watch.initialPushNeeded=true;
                        }
                    }
                    if(sent)emitCpDim(3,dim,illum,car,r[0],r[2],r[1],0);
                    else emitCpDim(3,dim,illum,car,r[0],r[2],r[1],1);
                    appearanceDiag(r[0],car,r[1],r[2]);
                    return;
                }
            } catch(Throwable unavailable) { }
        }
    }
    static void countAppearancePush() { appearancePushes++; }
    /** Re-arms the one forced send and calls the private DipoService.setNightMode(car): our hook maps the value, stock
     * sends it to e/b.setNightMode, JNI and hooks.c. Without that method, the one e/b-typed field's public
     * setNightMode(night) gets the mapped value directly. */
    static boolean pushNightMode(Object svc,boolean car,boolean night) {
        return pushNightModeChecked(svc,car,night,Long.MIN_VALUE)>0;
    }
    /** Returns 1 on send, 0 on failure, -1 if cpCarNightSeq moved before the send armed. */
    static int pushNightModeChecked(Object svc,boolean car,boolean night,long expectedSeq) {
        java.lang.reflect.Method set;
        try {
            set=svc.getClass().getDeclaredMethod("setNightMode",Boolean.TYPE);
            set.setAccessible(true);
        } catch(Throwable missing) {
            if(expectedSeq!=Long.MIN_VALUE) {
                synchronized(APPEARANCE_LOCK) {
                    if(cpCarNightSeq!=expectedSeq)return -1;
                }
            }
            return pushSenderNightMode(svc,night)?1:0;
        }
        synchronized(APPEARANCE_LOCK) {
            if(expectedSeq!=Long.MIN_VALUE&&cpCarNightSeq!=expectedSeq)return -1;
            initialNightModeService=new java.lang.ref.WeakReference<Object>(svc);
        }
        Long prev=pushExpectedCarNightSeq.get();
        if(expectedSeq!=Long.MIN_VALUE)pushExpectedCarNightSeq.set(Long.valueOf(expectedSeq));
        try {
            set.invoke(svc,Boolean.valueOf(car));
            kickUiSync();
            return 1;
        } catch(Throwable failed) {
            consumeInitialNightMode(svc);
            return 0;
        } finally {
            if(expectedSeq!=Long.MIN_VALUE) {
                if(prev==null)pushExpectedCarNightSeq.remove();
                else pushExpectedCarNightSeq.set(prev);
            }
        }
    }
    static boolean pushSenderNightMode(Object svc,boolean night) {
        try {
            Object sender=null;
            boolean seen=false;
            for(java.lang.reflect.Field f:svc.getClass().getDeclaredFields()) {
                if(!NIGHT_SENDER.equals(f.getType().getName()))continue;
                if(seen)return false;
                seen=true;
                f.setAccessible(true);
                sender=f.get(svc);
            }
            if(sender==null)return false;
            sender.getClass().getMethod("setNightMode",Boolean.TYPE).invoke(sender,Boolean.valueOf(night));
            kickUiSync();
            return true;
        } catch(Throwable unavailable) { return false; }
    }
    /** sys.danpung.cpappear: v1;policy;carNight;eff;setting;pushes (digits, v, ';' and '-' only). */
    static void appearanceDiag(int policy,int car,int eff,int setting) {
        int pushes=appearancePushes;
        if(pushes>9999)pushes=9999;
        try {
            Class.forName("android.os.SystemProperties").getMethod("set",String.class,String.class)
                    .invoke(null,PROP_APPEARANCE_DIAG,"v1;"+policy+";"+car+";"+eff+";"+setting+";"+pushes);
        } catch(Throwable error) { }
    }

    interface AutoCarPlayOps {
        String prop(String key);
        boolean postDelayed(Runnable task,long delayMs);
        boolean isActivated(Object dipoService);
        boolean isTearingDown();
        boolean isPowerOff(Object dipoService);
        boolean isScreenOn(Object dipoService);
        boolean isRearViewOn(Object dipoService);
        int getPhoneCall(Object dipoService);
        int getCallStatus(Object dipoService);
        boolean isSiri(Object dipoService);
        boolean isVuiActive(Object dipoService);
        boolean isSoundSettingsFocused(Object dipoService);
        int getScreen(Object dipoService);
        int getMainAudio(Object dipoService);
        String foregroundActivity(Object dipoService);
        int vehicleAudioMode(Object dipoService);
        boolean isMusicPlaying(Object dipoService);
        void startDipoActivity(Object dipoService,int mode);
        boolean acquireAudioFocusAndMicom(Object dipoService);
        void requestMainAudio(Object dipoService);
        void playExplicit(Object dipoService);
        void log(String msg);
    }

    static final class AutoCarPlayReflect implements AutoCarPlayOps, ScreenOps {
        public ScreenSample video(long gen) {
            DanpungProjectionOwner owner=current;
            if(owner==null||owner.screenChannel==null)return null;
            ScreenSample sample=owner.screenChannel.read();
            synchronized(owner) {
                return sample!=null && owner.screenLiveLocked(gen) && owner.screenOffer==sample.offer ?
                        sample : null;
            }
        }
        public boolean videoSafe(Object svc,boolean stopped) {
            try {
                Class<?> ds=Class.forName("com.daudio.app.dipo.service.DipoService");
                if(read(ds,"at",null)!=svc || btCall()!=0 ||
                        !Boolean.valueOf(stopped).equals(read(ds,"iD",svc)))return false;
                Object camera=field(svc,"fP");
                return camera!=null && !boolMethod(camera,"isFrontViewOn",true);
            } catch(Throwable unavailable) {return false;}
        }
        public Handler commandHandler(CarPlayService cp) {
            try{return (Handler)read(CarPlayService.class,"mSendCommandHandler",cp);}
            catch(Throwable unavailable){return null;}
        }
        public boolean videoCommand(ScreenTask task,int command) {
            try {
                // Run on the OEM command Handler. Calling its public async wrapper here
                // would enqueue a second, unguarded task that could outlive this phone.
                String method; Class<?>[] types; Object[] args;
                if(command==ScreenTask.TAKE) {
                    method="TccCarPlayNativeMethod_ChangeModeTakeScreen";
                    types=new Class<?>[]{Integer.TYPE,Integer.TYPE,Integer.TYPE};
                    // Same as every stock HKMC_DiPO take (e/b, az): UserInitiated, UserInitiated, AnyTime.
                    // A NiceToHave take was refused by a phone that owns the screen with UserInitiated.
                    args=new Object[]{2,2,1};
                } else if(command==ScreenTask.REENTER) {
                    method="TccCarPlayNativeMethod_RequestUI";
                    types=new Class<?>[]{String.class};args=new Object[]{""};
                } else if(command==ScreenTask.KEYFRAME) {
                    method="TccCarPlayNativeMethod_ForceKeyFrame";
                    types=new Class<?>[0];args=new Object[0];
                } else if(command==ScreenTask.RELEASE) {
                    method="TccCarPlayNativeMethod_ChangeModeUntakeScreen";
                    types=new Class<?>[0];args=new Object[0];
                } else return false;
                java.lang.reflect.Method m=CarPlayService.class.getDeclaredMethod(method,types);
                m.setAccessible(true);
                if(!task.allowed(command))return false;
                return Integer.valueOf(0).equals(m.invoke(task.owner.service,args));
            } catch(Throwable unavailable) {return false;}
        }
        private volatile Handler fallbackHandler;
        private Handler handler() {
            Handler h=Bridge.handler();
            if(h!=null)return h;
            Handler fh=fallbackHandler;
            if(fh!=null)return fh;
            synchronized(this) {
                if(fallbackHandler==null) {
                    android.os.Looper looper=android.os.Looper.getMainLooper();
                    if(looper!=null)fallbackHandler=new Handler(looper);
                }
                return fallbackHandler;
            }
        }
        private static Object field(Object target,String name) throws Exception {
            if(target==null)return null;
            java.lang.reflect.Field f=stockField(target.getClass(),name);
            f.setAccessible(true);
            return f.get(target);
        }
        private static boolean boolMethod(Object target,String name,boolean fallback) {
            if(target==null)return fallback;
            try {
                java.lang.reflect.Method m=target.getClass().getDeclaredMethod(name);
                m.setAccessible(true);
                Object r=m.invoke(target);
                return r instanceof Boolean?((Boolean)r).booleanValue():fallback;
            } catch(Throwable error) { return fallback; }
        }
        private static int intMethod(Object target,String name,int fallback) {
            if(target==null)return fallback;
            try {
                java.lang.reflect.Method m=target.getClass().getMethod(name);
                Object r=m.invoke(target);
                return r instanceof Integer?((Integer)r).intValue():fallback;
            } catch(Throwable error) { return fallback; }
        }
        public String prop(String key) { return sysProp(key); }
        public boolean postDelayed(Runnable task,long delayMs) {
            try {
                Handler h=handler();
                return h!=null&&h.postDelayed(task,delayMs);
            } catch(Throwable error) { return false; }
        }
        public boolean isActivated(Object svc) { return boolMethod(svc,"er",false); }
        public boolean isTearingDown() {
            try {
                if("1".equals(sysProp(PROP_CP_STOPPING)))return true;
                DanpungProjectionOwner o=current;
                if(o!=null) {
                    synchronized(o) {
                        if(o.disconnectRequested)return true;
                        if(o.stopPeer!=null)return true;
                        if(o.cancelTarget!=null)return true;
                        if(o.aaSuppressedGen>=0L&&o.aaSuppressedGen==o.generation)return true;
                    }
                }
            } catch(Throwable error) { }
            return false;
        }
        public boolean isPowerOff(Object svc) { return boolMethod(svc,"isPowerOff",true); }
        public boolean isScreenOn(Object svc) {
            try {
                Object modes=field(svc,"fI");
                if(modes!=null)return boolMethod(modes,"isScreenOn",false);
            } catch(Throwable error) { }
            return boolMethod(svc,"isScreenOn",false);
        }
        public boolean isRearViewOn(Object svc) {
            try {
                Object modes=field(svc,"fI");
                if(modes!=null)return boolMethod(modes,"isRearViewOn",true);
            } catch(Throwable error) { }
            return true;
        }
        public int getPhoneCall(Object svc) {
            try {
                Object mode=field(svc,"dY");
                if(mode!=null)return intMethod(mode,"getPhoneCall",-1);
            } catch(Throwable error) { }
            return -1;
        }
        public int getCallStatus(Object svc) {
            try {
                Object mode=field(svc,"dY");
                if(mode!=null)return intMethod(mode,"getCallStatus",-1);
            } catch(Throwable error) { }
            return -1;
        }
        public boolean isSiri(Object svc) { return boolMethod(svc,"ew",true); }
        public boolean isVuiActive(Object svc) {
            try {
                Object iq=field(svc,"iq");
                if(iq!=null&&boolMethod(iq,"nC",false))return true;
                Object in=field(svc,"in");
                if(in!=null&&boolMethod(in,"it",false))return true;
            } catch(Throwable error) { }
            return false;
        }
        public boolean isSoundSettingsFocused(Object svc) { return boolMethod(svc,"dO",true); }
        public int getScreen(Object svc) {
            try {
                Object mode=field(svc,"dY");
                if(mode!=null)return intMethod(mode,"getScreen",-1);
            } catch(Throwable error) { }
            return -1;
        }
        public int getMainAudio(Object svc) {
            try {
                Object mode=field(svc,"dY");
                if(mode!=null)return intMethod(mode,"getMainAudio",-1);
            } catch(Throwable error) { }
            return -1;
        }
        public boolean isMusicPlaying(Object svc) {
            try {
                Object v=field(svc,"go");
                return v instanceof Boolean&&((Boolean)v).booleanValue();
            } catch(Throwable error) { return false; }
        }
        public String foregroundActivity(Object svc) {
            try {
                android.app.ActivityManager am=(android.app.ActivityManager)((Context)svc).getSystemService("activity");
                java.util.List<android.app.ActivityManager.RunningTaskInfo> tasks=am.getRunningTasks(1);
                if(tasks==null||tasks.isEmpty())return null;
                android.content.ComponentName top=tasks.get(0).topActivity;
                return top==null?null:top.getClassName();
            } catch(Throwable error) { return null; }
        }
        public int vehicleAudioMode(Object svc) {
            try { return intMethod(field(svc,"fI"),"getCurrentMode",-1); }
            catch(Throwable error) { return -1; }
        }
        public void startDipoActivity(Object svc,int mode) {
            if(svc==null)return;
            try {
                long gen;
                synchronized(AutoCarPlay.class) { gen=AutoCarPlay.cpSessionGen; }
                try { svc.getClass().getMethod("Z",Integer.TYPE).invoke(svc,Integer.valueOf(mode)); }
                catch(Throwable failed) { WirelessPolicy.trace(12,gen,12);return; }
                postDelayed(new AutoCarPlayTask(AutoCarPlay.STAGE_CHECK_FRONT,svc,gen),600);
            } catch(Throwable error) { }
        }
        public boolean acquireAudioFocusAndMicom(Object svc) {
            if(svc==null)return false;
            try {
                Object am=field(svc,"fK");
                if(am==null)return false;
                java.lang.reflect.Method req=svc.getClass().getDeclaredMethod("a",android.media.AudioManager.class);
                req.setAccessible(true);
                Object r=req.invoke(svc,am);
                boolean granted=r instanceof Boolean&&((Boolean)r).booleanValue();
                java.lang.reflect.Method setFocus=svc.getClass().getDeclaredMethod("o",Boolean.TYPE);
                setFocus.setAccessible(true);
                setFocus.invoke(svc,Boolean.valueOf(granted));
                if(boolMethod(svc,"ci",false)) {
                    svc.getClass().getMethod("eL").invoke(svc);
                    return true;
                }
            } catch(Throwable error) { }
            return false;
        }
        public void requestMainAudio(Object svc) {
            if(svc==null)return;
            try {
                Object player=field(svc,"fH");
                if(player!=null) {
                    try { player.getClass().getMethod("x").invoke(player); } catch(Throwable ignored) { }
                    Object cp=field(player,"al");
                    if(cp!=null) {
                        cp.getClass().getMethod("changeModeUntakeMainAudio").invoke(cp);
                        return;
                    }
                }
                DanpungProjectionOwner o=current;
                if(o!=null&&o.service!=null) {
                    o.service.getClass().getMethod("changeModeUntakeMainAudio").invoke(o.service);
                }
            } catch(Throwable error) { }
        }
        public void playExplicit(Object svc) {
            if(svc==null)return;
            try {
                svc.getClass().getMethod("k",Boolean.TYPE).invoke(svc,Boolean.TRUE);
            } catch(Throwable error) { }
        }
        public void log(String msg) { DanpungProjectionOwner.log(msg); }
    }

    /** DPS1 is private to this DiPO service lifetime. File identity never follows
     * a reconnect. The native creation offer precedes the SDK creation delegate. */
    static final class ScreenSample {
        final int offer, stream, flags;
        static final int READY=3, LOST=15, RETIRED=31, CLOSED=32;
        ScreenSample(int offer,int stream,int flags) {
            this.offer=offer;this.stream=stream;this.flags=flags;
        }
    }
    static final class ScreenChannel {
        static final int MAGIC=0x44505331;
        final java.io.File file;
        final long nonce;
        ScreenChannel(java.io.File f,long n) {file=f;nonce=n;}
        static ScreenChannel create(CarPlayService svc) {
            java.io.File tmp=null;
            try {
                java.io.File dir=(java.io.File)Context.class.getMethod("getFilesDir").invoke(svc);
                if(dir==null)return null;
                java.io.File dest=new java.io.File(dir,"danpung-screen.state");
                long nonce=java.util.UUID.randomUUID().getLeastSignificantBits();
                tmp=java.io.File.createTempFile("screen-",".new",dir);
                byte[] row=new byte[32];
                java.nio.ByteBuffer.wrap(row).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(MAGIC).putLong(nonce);
                java.io.FileOutputStream out=new java.io.FileOutputStream(tmp);
                try {out.write(row);} finally {out.close();}
                // Never truncate the mapped inode. Rename a new one before admitting any offer.
                if(!tmp.renameTo(dest))return null;
                return new ScreenChannel(dest,nonce);
            } catch(Throwable unavailable) {return null;}
            finally {if(tmp!=null)tmp.delete();}
        }
        ScreenSample read() {
            for(int attempt=0;attempt<2;attempt++) {
                try {
                    byte[] row=new byte[32];
                    java.io.DataInputStream in=new java.io.DataInputStream(new java.io.FileInputStream(file));
                    try {in.readFully(row);if(in.read()!=-1)return null;} finally {in.close();}
                    java.nio.ByteBuffer b=java.nio.ByteBuffer.wrap(row).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    if(b.getInt()!=MAGIC || b.getLong()!=nonce)return null;
                    int seq=b.getInt(),offer=b.getInt(),stream=b.getInt(),flags=b.getInt(),seq2=b.getInt();
                    if(seq>0 && ((seq&1)!=0 || seq!=seq2)) {
                        if(attempt==0) { Thread.yield(); continue; }
                        return null;
                    }
                    if(seq<=0 || offer<=0 || stream<0 ||
                            flags<0 || flags>ScreenSample.CLOSED || (stream==0 && flags!=0 && flags!=ScreenSample.CLOSED))
                        return null;
                    return new ScreenSample(offer,stream,flags);
                } catch(Throwable unavailable) {return null;}
            }
            return null;
        }
    }
    interface ScreenOps {
        ScreenSample video(long generation);
        boolean videoSafe(Object svc,boolean stopped);
        Handler commandHandler(CarPlayService cp);
        boolean videoCommand(ScreenTask task,int command);
    }
    ScreenChannel screenChannel;
    int screenOffer, lastScreenOffer, lastScreenAttempt;
    long screenGeneration=-1L, lastKeyNs=-1L;
    ScreenTask screenTask;
    void cancelScreenLocked() {
        if(screenTask!=null)screenTask.queue.removeCallbacks(screenTask);
        screenTask=null;
    }
    void bindScreenLocked(ScreenSample sample) {
        cancelScreenLocked();screenOffer=0;screenGeneration=-1L;lastScreenAttempt=0;lastKeyNs=-1L;
        if(sample==null || sample.offer<=lastScreenOffer)return;
        lastScreenOffer=sample.offer;
        if(sample.flags==ScreenSample.CLOSED)return;
        screenOffer=sample.offer;screenGeneration=generation;
        panelChanged();
    }
    boolean screenLiveLocked(long gen) {
        return current==this && gen==generation && screenGeneration==gen && screenOffer>0 &&
                !closing && !nativeFinalized && nativeStarted && !nativeWired && !Bridge.sUsb &&
                !disconnectRequested && !endPosted && stopPeer==null && cancelTarget==null &&
                aaSuppressedGen!=gen;
    }
    /** Admission only, immediately before an explicit Vehicle button launch. Never takes the screen. */
    public static boolean allowDemoScreen() {
        return screenBlock(false,false)==0;
    }
    private volatile PanelLifecycle panelLifecycle;

    // KitKat dispatches this inside super.onResume(). Finish the OEM method
    // before rechecking, without retaining an Activity or watching the queue.
    // All lifecycle calls, including service attach/stop, run on the main looper.
    static final class PanelLifecycle implements Application.ActivityLifecycleCallbacks, Runnable {
        final Handler main=new Handler(android.os.Looper.getMainLooper());
        volatile boolean paused;
        boolean pending;
        long generation, session;

        void cancel() {
            pending=false;
            main.removeCallbacks(this);
        }
        public void onActivityResumed(Activity activity) {
            DanpungProjectionOwner owner=current;
            if(owner==null || owner.panelLifecycle!=this || !DIPO_ACTIVITY.equals(activity.getClass().getName()))return;
            cancel();
            generation=owner.generation;
            synchronized(AutoCarPlay.class) { session=AutoCarPlay.cpSessionGen; }
            pending=main.post(this);
        }
        public void run() {
            if(!pending)return;
            pending=false;
            DanpungProjectionOwner owner=current;
            if(owner==null || owner.panelLifecycle!=this || generation!=owner.generation)return;
            synchronized(AutoCarPlay.class) {
                if(session!=AutoCarPlay.cpSessionGen)return;
                paused=false;
            }
            panelChanged();
        }
        public void onActivityCreated(Activity activity,Bundle state) { }
        public void onActivityStarted(Activity activity) { }
        public void onActivityPaused(Activity activity) { } // Immediate OEM hook below.
        public void onActivityStopped(Activity activity) { }
        public void onActivitySaveInstanceState(Activity activity,Bundle state) { }
        public void onActivityDestroyed(Activity activity) { }
    }

    /** Only invalidate here. Stock listeners may hold the audio or activity lock. */
    public static void panelChanged() {
        try { kr.danpung.cpc.DanpungClimate.panelChanged(); }
        catch (Throwable unavailable) { }
    }

    // getRunningTasks may still see the old top while onPause is executing.
    public static void screenPaused() {
        DanpungProjectionOwner owner=current;
        PanelLifecycle listener=owner==null?null:owner.panelLifecycle;
        if(listener!=null) {
            listener.paused=true;
            listener.cancel();
        }
        panelChanged();
        screenInterrupted();
    }
    /** Read-only, sampled off the display and audio callbacks. */
    public static boolean allowMusicPanel() {return panelBlock(true)==0;}
    /** As above, but also while the iPhone does not play or another source is on: its gauge is still on the screen.
     * 0 open, 1 no live wireless session, 2 CarPlay not in front, 3 no picture, 4 call, 5 rear camera,
     * 6 power or screen off, 7 Siri or voice, 8 closing or sound settings, 9 Bluetooth call, front camera or video stopped. */
    public static int volumeGate() {return panelBlock(false);}
    private static int panelBlock(boolean music) {
        DanpungProjectionOwner owner=current;
        PanelLifecycle listener=owner==null?null:owner.panelLifecycle;
        if(listener==null)return 1;
        if(listener.paused)return 2;
        int why=screenBlock(true,music);
        if(why!=0)return why;
        return current!=owner || owner.panelLifecycle!=listener?1:listener.paused?2:0;
    }
    /** 0 or the first reason, numbered as in volumeGate(). 10: the iPhone does not own the car's music. */
    private static int screenBlock(boolean settings,boolean music) {
        try {
            DanpungProjectionOwner owner=current;
            AutoCarPlayOps auto=AutoCarPlay.ops;
            if(owner==null || !(auto instanceof ScreenOps))return 1;
            long gen=owner.generation, session;
            Object svc;
            synchronized(AutoCarPlay.class) {
                session=AutoCarPlay.cpSessionGen;
                svc=AutoCarPlay.liveService;
                if(svc==null || AutoCarPlay.liveTransport!=1 ||
                        !AutoCarPlay.currentSessionLocked(svc,session))return 1;
            }
            synchronized(owner) { if(!owner.screenLiveLocked(gen))return 1; }
            ScreenOps video=(ScreenOps)auto;
            if(!auto.isActivated(svc))return 1;
            int guard=AutoCarPlay.blockedBy(auto,svc,settings);
            if(guard!=0)return guard;
            if(!video.videoSafe(svc,false))return 9;
            if(auto.getScreen(svc)!=1 || isAaProjectionActive() ||
                    !DIPO_ACTIVITY.equals(auto.foregroundActivity(svc)))return 2;
            if(music && (auto.getMainAudio(svc)!=1 || auto.vehicleAudioMode(svc)!=115))return 10;
            ScreenSample sample=video.video(gen);
            if(sample==null || sample.stream<=0 || sample.flags!=ScreenSample.READY)return 3;
            synchronized(AutoCarPlay.class) {
                if(AutoCarPlay.ops!=auto || AutoCarPlay.liveTransport!=1 ||
                        !AutoCarPlay.currentSessionLocked(svc,session))return 1;
            }
            synchronized(owner) {
                if(!owner.screenLiveLocked(gen))return 1;
                return owner.screenOffer==sample.offer?0:3;
            }
        } catch(Throwable unavailable) {return 1;}
    }

    public static void screenInterrupted() {
        DanpungProjectionOwner owner=current;
        if(owner!=null)synchronized(owner){owner.cancelScreenLocked();}
        AutoCarPlay.onScreenInterrupted();
    }
    public static void screenResourceRequest(Object transfer) {
        if(!(transfer instanceof Enum) || !"NA".equals(((Enum<?>)transfer).name()))screenInterrupted();
    }
    /** Acknowledging our temporary screen Take may otherwise finish the foreground
     * Activity. Preserve only this listener's first echo, never another vehicle
     * request, a camera, a call, or a transition after the bounded transaction. */
    public static boolean holdScreenEcho(Object listener,boolean accessory) {
        if(!accessory || listener==null)return false;
        try {
            DanpungProjectionOwner o=current; if(o==null)return false;
            ScreenTask task; int step;
            synchronized(o) {
                task=o.screenTask;
                if(task==null || !task.taking || task.heldEcho || task.stage==ScreenTask.RELEASE)return false;
                step=task.stage;
            }
            if(read(task.svc.getClass(),"jV",task.svc)!=listener || task.auto.getScreen(task.svc)!=2)return false;
            ScreenSample sample=task.sample(step);
            if(sample==null || (sample.flags!=ScreenSample.LOST && sample.flags!=ScreenSample.RETIRED))return false;
            synchronized(o) {
                if(!task.current(step) || task.heldEcho)return false;
                task.heldEcho=true;
                return true;
            }
        } catch(Throwable unavailable) {return false;}
    }
    /** Stop/timeout never precedes ProcessFrames returning. A queued old OEM
     * callback cannot belong to the newer worker still delivering accepted frames. */
    public static boolean staleScreenEnd(Object listener) {
        try {
            DanpungProjectionOwner owner=current;
            AutoCarPlayOps auto=AutoCarPlay.ops;
            if(owner==null || !(auto instanceof ScreenOps))return false;
            long gen; int previous;
            synchronized(owner) {
                gen=owner.generation;previous=owner.lastScreenAttempt;
                if(previous==0 || !owner.screenLiveLocked(gen))return false;
            }
            Object svc=read(listener.getClass(),"R",listener);
            ScreenOps api=(ScreenOps)auto;
            if(!auto.isActivated(svc)||auto.getScreen(svc)!=1||!DIPO_ACTIVITY.equals(auto.foregroundActivity(svc))||
                    !AutoCarPlay.safeGuards(auto,svc,false)||!api.videoSafe(svc,false))return false;
            ScreenSample s=api.video(gen);
            synchronized(owner) {
                return owner.screenLiveLocked(gen) && s!=null && s.offer==owner.screenOffer &&
                        s.stream>previous && s.flags==ScreenSample.READY;
            }
        } catch(Throwable unavailable) {return false;}
    }
    public static void screenTimeout(Object listener) {screenCallback(listener,1);}
    public static void screenStopped(Object listener) {screenCallback(listener,2);}
    public static void screenDecodeFailure(CarPlayService service, int error) {
        if (error < 1 || error > 3) return;
        try {
            DanpungProjectionOwner owner = owner(service);
            Class<?> type = Class.forName("com.daudio.app.dipo.service.DipoService");
            if (owner != null) owner.screenEvent(read(type, "at", null), 3);
        } catch (Throwable ignored) { }
    }
    static void screenCallback(Object listener,int event) {
        panelChanged();
        try {
            DanpungProjectionOwner o=current;
            if(o!=null)o.screenEvent(read(listener.getClass(),"R",listener),event);
        } catch(Throwable ignored) { }
    }
    void screenEvent(Object svc,int event) {
        AutoCarPlayOps auto=AutoCarPlay.ops;
        if(svc==null || !(auto instanceof ScreenOps))return;
        ScreenOps ops=(ScreenOps)auto;
        long gen;
        synchronized(this){gen=generation;if(!screenLiveLocked(gen))return;}
        ScreenSample s=ops.video(gen);
        Handler queue=ops.commandHandler(service);
        if(s==null || s.stream<=0 || queue==null || (event==3?s.flags!=ScreenSample.READY:s.flags!=ScreenSample.LOST))
            return;
        if(!auto.isActivated(svc)||!DIPO_ACTIVITY.equals(auto.foregroundActivity(svc))||
                auto.getScreen(svc)!=1 || !AutoCarPlay.safeGuards(auto,svc,false) ||
                !ops.videoSafe(svc,event!=3) || isAaProjectionActive())return;
        long now=monoNs();
        synchronized(this) {
            if(!screenLiveLocked(gen)||s.offer!=screenOffer || s.stream<=lastScreenAttempt)return;
            ScreenTask old=screenTask;
            if(event==2) {
                if(old==null || old.svc!=svc || old.stage!=ScreenTask.WAIT_STOP || old.stream!=s.stream ||
                        old.offer!=s.offer || now<old.since || now-old.since>2000000000L)return;
                lastScreenAttempt=s.stream;
                old.stage=ScreenTask.TAKE; old.scheduleLocked(350L);
            } else {
                if(old!=null && old.stream==s.stream && old.stage!=ScreenTask.KEYFRAME)return;
                if(event==3 && lastKeyNs>=0 && (now<lastKeyNs || now-lastKeyNs<2000000000L))return;
                cancelScreenLocked();
                screenTask=new ScreenTask(this,svc,gen,s,queue,auto,ops,now);
                if(event==3) {
                    lastKeyNs=now;screenTask.stage=ScreenTask.KEYFRAME;screenTask.scheduleLocked(350L);
                } else screenTask.scheduleLocked(2000L);
            }
        }
    }

    /** One attempt per decoded stream. All calls run on the stock command handler.
     * Screen-only ownership and physical type-110 teardown are independent signals. */
    static final class ScreenTask implements Runnable {
        static final int WAIT_STOP=0, TAKE=1, REENTER=2, KEYFRAME=3, RELEASE=4;
        final DanpungProjectionOwner owner;
        final Object svc;
        final long gen,since;
        final int offer,stream;
        final Handler queue;
        final AutoCarPlayOps auto;
        final ScreenOps ops;
        int stage, budget=19;
        boolean taking,heldEcho;
        ScreenTask(DanpungProjectionOwner o,Object d,long g,ScreenSample s,Handler h,AutoCarPlayOps a,ScreenOps api,long t) {
            owner=o;svc=d;gen=g;offer=s.offer;stream=s.stream;queue=h;auto=a;ops=api;since=t;
        }
        boolean current(int step) {
            long now=monoNs();
            synchronized(owner) {
                return now>=since && now-since<=4000000000L && owner.screenTask==this &&
                       AutoCarPlay.ops==auto && owner.screenLiveLocked(gen) && stage==step;
            }
        }
        void scheduleLocked(long delay) {
            queue.removeCallbacks(this);
            if(!queue.postDelayed(this,delay))owner.cancelScreenLocked();
        }
        ScreenSample sample(int step) {
            if(!current(step)||isAaProjectionActive()||!auto.isActivated(svc)||
                    !DIPO_ACTIVITY.equals(auto.foregroundActivity(svc))||!AutoCarPlay.safeGuards(auto,svc,false)||
                    !ops.videoSafe(svc,step!=KEYFRAME))return null;
            ScreenSample s=ops.video(gen);
            return s!=null && s.offer==offer && s.stream==stream ? s : null;
        }
        boolean allowed(int step) {
            ScreenSample s=sample(step);
            if(s==null)return false;
            if(step==RELEASE)
                return taking && (s.flags==ScreenSample.LOST || s.flags==ScreenSample.RETIRED) &&
                        auto.getScreen(svc)==2 && current(step);
            int expected=step==KEYFRAME?ScreenSample.READY:step==TAKE?ScreenSample.LOST:ScreenSample.RETIRED;
            return s.flags==expected && auto.getScreen(svc)==(step==REENTER?2:1) && current(step);
        }
        void complete() {
            synchronized(owner){if(owner.screenTask==this)owner.cancelScreenLocked();}
        }
        void releaseAfter(long delay) {
            synchronized(owner) {
                if(current(REENTER)) { stage=RELEASE; scheduleLocked(delay); }
                else if(owner.screenTask==this) owner.cancelScreenLocked();
            }
        }
        public void run() {
            try {
                int step;
                synchronized(owner){step=stage;}
                if(!current(step) || step==WAIT_STOP) {complete();return;}
                if(step==REENTER && !allowed(step)) {
                    ScreenSample s=sample(step);
                    int mode=auto.getScreen(svc);
                    if(s!=null && (s.flags==ScreenSample.LOST || s.flags==ScreenSample.RETIRED) &&
                            (mode==1 || mode==2)) {
                        synchronized(owner) {
                            if(current(step) && budget>0) { budget--; scheduleLocked(100L); return; }
                        }
                        if(mode==2) {releaseAfter(0L);return;}
                    }
                    complete();return;
                }
                if(!allowed(step)) {complete();return;}
                if(step==TAKE) synchronized(owner) { if(!current(step))return; taking=true; }
                boolean accepted=ops.videoCommand(this,step);
                auto.log("cp video command="+step+" submitted="+(accepted?1:0));
                if(step==TAKE && accepted) {
                    synchronized(owner) {
                        if(current(step)) {stage=REENTER;scheduleLocked(100L);return;}
                    }
                }
                // If the peer accepted Take but never reopened, relinquish only
                // our own still-current Take. Never reenter after a user action.
                if(step==REENTER) { releaseAfter(accepted?1000L:0L); return; }
            } catch(Throwable unavailable) { }
            complete();
        }
    }

    static final class AutoCarPlayTask implements Runnable {
        final int stage;final Object service;final long gen;
        AutoCarPlayTask(int stage,Object service,long gen) { this.stage=stage;this.service=service;this.gen=gen; }
        public void run() {
            if(stage==AutoCarPlay.STAGE_CHECK_FRONT) {
                AutoCarPlay.observeFront(service,gen);
                return;
            }
            if(!WirelessPolicy.available()) {
                // A disabled timer must not leave a play window open until a later screen callback.
                // No JNI decision is possible here. Only retire this task's own registration.
                synchronized(AutoCarPlay.class) {
                    DanpungProjectionOwner owner=current;
                    if(service==AutoCarPlay.liveService&&gen==AutoCarPlay.cpSessionGen
                            &&owner!=null&&owner.autoOwnerId==AutoCarPlay.liveOwnerId
                            &&owner.generation==AutoCarPlay.liveOwnerGeneration)
                        AutoCarPlay.cancelTasksLocked();
                }
                return;
            }
            if(stage==AutoCarPlay.STAGE_ENTER)AutoCarPlay.runEnter(service,gen);
            else if(stage==AutoCarPlay.STAGE_FIRST_FRAME_RETRY)AutoCarPlay.runFirstFrameRetry(service,gen);
            else if(stage==AutoCarPlay.STAGE_PLAY||stage==AutoCarPlay.STAGE_PLAY_SCREEN||stage==AutoCarPlay.STAGE_PLAY_RETRY)
                AutoCarPlay.runPlay(service,gen,stage);
        }
    }

    static final class ResumeIntent {
        final String peer;
        final boolean cpScreen, playing;
        final int powerCycle;
        final long captured;
        ResumeIntent(String peer,boolean screen,boolean playing,int powerCycle) {
            this.peer=peer;this.cpScreen=screen;this.playing=playing;this.powerCycle=powerCycle;
            captured=android.os.SystemClock.uptimeMillis();
        }
        boolean matches(String other) { return peer!=null&&peer.equals(other); }
    }
    static final class AutoCarPlay {
        static final String PROP_AUTOENTER="persist.danpung.switch.autoenter";
        static final String PROP_AUTOPLAY="persist.danpung.switch.autoplay";
        static final long ENTER_FALLBACK_MS=1200L;
        static final long FIRST_FRAME_RETRY_MS=250L;
        static final int FIRST_FRAME_MAX_CHECKS=36;
        static final long PLAY_DELAY_ACTIVATED_MS=1500L;
        static final long PLAY_DELAY_SCREEN_MS=600L;
        static final long PLAY_RETRY_DELAY_MS=1500L;
        static final int STAGE_ENTER=1;
        static final int STAGE_PLAY=2;
        static final int STAGE_PLAY_RETRY=3;
        static final int STAGE_PLAY_SCREEN=4;
        static final int STAGE_FIRST_FRAME_RETRY=5, STAGE_CHECK_FRONT=6;
        // Scalar commands shared with d-wireless/wireless_cp.rs.
        static final int ACTIVATION=20, LIVE=21, PLAY_WINDOW=22, MAIN_AUDIO=23, FIRST_FRAME=24;
        static final int REPEATED_WIRELESS=2, REPEATED_WIRED=3, RESUME=4;
        static final int ALLOW=1, CLOSE=2, DEFER=3, OBSERVE=4;
        static final int FOCUS=1, REQUEST_MAIN=2, PLAY=3, ALREADY_PLAYING=4;
        static final int FRAME_WAIT=1, FRAME_READY=2;
        static final AutoCarPlayOps DEFAULT_OPS=new AutoCarPlayReflect();
        static volatile AutoCarPlayOps ops=DEFAULT_OPS;
        static long cpSessionGen;
        static final int ACTIVE=1, SCREEN=2, AUDIO_FOCUS=4, PLAYING=8, WIRELESS=16, WIRED=32, REQUESTED=64;
        private static int sessionFacts;
        private static int sessionPower;

        private static void publishLocked(int facts) {
            boolean changed=sessionFacts!=facts;
            sessionFacts=facts;
            try {
                if(changed||WirelessPolicy.needsResync(3))WirelessPolicy.publish(3,cpSessionGen,facts);
            } catch(Throwable ignored) { }
        }
        static synchronized void observe(Object svc,long gen,int mask,int facts) {
            if((sessionFacts&ACTIVE)!=0&&currentSessionLocked(svc,gen))
                // Preserve API 19 porter compatibility without a dynamic bitwise complement.
                publishLocked((sessionFacts-(sessionFacts&mask))|facts);
        }
        static synchronized boolean autoAllowed(Object svc,long gen) {
            return currentSessionLocked(svc,gen)&&(liveTransport!=1||WirelessPolicy.permitsAuto(1,sessionPower));
        }
        static boolean playDone, playAttempted, initialWindowClosed, screenPlayArmed, mainRequested;
        static Object liveService;
        static int liveTransport=-1;
        static Object liveOwnerId;
        static long liveOwnerGeneration=-1L;
        static String livePeer;
        static String foregroundAtActivation;
        static boolean screenRecoverySent;
        static boolean firstFrameCancelled;
        static int firstFrameChecks;
        static ResumeIntent snapshot, pendingResume, activeResume;

        static String currentPeer() {
            DanpungProjectionOwner o=current;
            if(o==null)return null;
            synchronized(o) {
                if(o.closing||o.nativeFinalized||o.nativeWired)return null;
                Peer peer=o.explicitConnect!=null?o.explicitConnect:o.active;
                if(peer!=null)return peer.key();
                // created() transfers only this session's handshake and user. The
                // first screen offer may precede delivery of its device details.
                if(o.createdSeen&&o.handshake!=null&&o.sessionOriginUser>=0)
                    return o.sessionOriginUser+":"+o.handshake;
                return null;
            }
        }
        static boolean userSelected() {
            DanpungProjectionOwner o=current;
            if(o==null)return false;
            synchronized(o) {
                return !o.closing&&!o.nativeFinalized&&(o.selectedAutoGeneration==o.generation||o.freshBondSessionLocked());
            }
        }
        static long ownerGeneration() {
            DanpungProjectionOwner o=current;
            return o==null?-1L:o.generation;
        }
        // The native owner can advance before DipoService.W() activates the next phone.
        // A replacement owner may start at the same counter. Do not retain its Context.
        static boolean currentSessionLocked(Object svc,long gen) {
            DanpungProjectionOwner owner=current;
            return WirelessPolicy.decide(LIVE,liveTransport,svc==liveService?1:0,
                    owner!=null&&owner.autoOwnerId==liveOwnerId?1:0,gen==cpSessionGen?1:0,
                    owner==null?-1L:owner.generation,liveOwnerGeneration)==1;
        }
        static int playWindowLocked(int stage,boolean blocked) {
            int flags=(playDone?1:0)|(playAttempted?2:0)|(initialWindowClosed?4:0)|(screenPlayArmed?8:0);
            return WirelessPolicy.decide(PLAY_WINDOW,stage,flags,blocked?1:0,sessionFacts,0L,0L);
        }
        static int firstFrame(ScreenSample sample) {
            return WirelessPolicy.decide(FIRST_FRAME,sample==null?-1:sample.flags,
                    sample==null?0:sample.stream,0,0,0L,0L);
        }
        static int mainAction(boolean focused,int main,boolean playing,boolean requested) {
            return WirelessPolicy.decide(MAIN_AUDIO,focused?1:0,main,playing?1:0,requested?1:0,0L,0L);
        }
        static synchronized boolean playLive(Object svc,long gen) {
            return !playDone&&currentSessionLocked(svc,gen);
        }
        static int modeCode(int mode) {
            switch(mode) {
                case 2: case 3: case 4: case 49: case 54: case 96: case 115: case 116: return mode;
                default: return -1;
            }
        }
        // DiPO may clear its screen/music state before Owner confirms that the last wireless
        // session ended. Save at the earlier callback, but only arm recovery on an attributed end.
        static ResumeIntent captureEnding() {
            return captureEnding(null);
        }
        static ResumeIntent captureEnding(ThemeNegEnd expected) {
            Object svc; String peer; long generation; int cycle;
            synchronized(AutoCarPlay.class) {
                if(expected!=null&&!themeEndCurrent(expected))return null;
                if(liveService==null||liveTransport!=1)return null;
                if(snapshot!=null)return snapshot;
                svc=liveService;peer=livePeer;generation=cpSessionGen;cycle=sessionPower;
            }
            AutoCarPlayOps o=ops;
            ResumeIntent observed=new ResumeIntent(peer,DIPO_ACTIVITY.equals(o.foregroundActivity(svc)),
                    o.isMusicPlaying(svc)&&o.getMainAudio(svc)==1&&o.vehicleAudioMode(svc)==115,cycle);
            synchronized(AutoCarPlay.class) {
                if(expected!=null&&!themeEndCurrent(expected))return null;
                if(svc!=liveService||generation!=cpSessionGen)return null;
                if(snapshot==null)snapshot=observed;
                return snapshot;
            }
        }
        static void dipoFinalizing(Object svc) {
            long generation;
            synchronized(AutoCarPlay.class) {
                if(liveService!=null&&liveService!=svc)return;
                generation=cpSessionGen;
            }
            captureEnding();
            DanpungProjectionOwner owner=current;
            synchronized(owner==null?AutoCarPlay.class:owner) {
                synchronized(AutoCarPlay.class) {
                    if(generation!=cpSessionGen||(liveService!=null&&liveService!=svc))return;
                    if(owner!=null&&current==owner)owner.cancelScreenLocked();
                    liveOwnerGeneration=-1L;
                    cancelTasksLocked();
                }
            }
        }
        static void nativeEnded(int transport,int requested) {
            if(transport!=1&&transport!=2)return;
            commitNativeEnd(requested,captureEnding());
        }
        static void commitNativeEnd(int requested,ResumeIntent ended) {
            synchronized(AutoCarPlay.class) {
                if(ended==null||snapshot!=ended)return;
                if(requested==1)WirelessPolicy.trace(12,cpSessionGen,11);
                pendingResume=requested==1?null:ended;
                liveService=null;liveTransport=-1;liveOwnerGeneration=-1L;livePeer=null;activeResume=null;snapshot=null;
                cancelTasksLocked();
            }
        }
        static boolean resumeOnly() {
            return "1".equals(sysProp("persist.danpung.music.resume"))&&"1".equals(sysProp("sys.danpung.diag"));
        }
        // Only the last verified wireless owner can restore media. Wired,
        // unknown, explicitly stopped or replaced sessions start silently.
        static boolean resumeAllowed(ResumeIntent intent) {
            if(intent==null||!intent.playing||!intent.matches(currentPeer()))return false;
            long elapsed=android.os.SystemClock.uptimeMillis()-intent.captured;
            return elapsed>=0&&elapsed<=960000L&&intent.powerCycle>=0
                    &&WirelessPolicy.powerCycle()==intent.powerCycle
                    &&WirelessPolicy.permitsAuto(1,intent.powerCycle);
        }
        static boolean hold(ResumeIntent intent,Object svc,boolean screen) {
            if(!screen&&resumeOnly()&&!resumeAllowed(intent))return true;
            if(intent==null)return false;
            AutoCarPlayOps o=ops;
            // A lost wireless session leaves DiPO for Home, the map or another
            // Activity. The pre-loss foreground is the user's screen choice.
            // A later choice after activation is checked against initialTop.
            if(screen)return !intent.cpScreen||!intent.matches(currentPeer())
                    ||!WirelessPolicy.permitsAuto(1,intent.powerCycle);
            return !intent.playing||o.vehicleAudioMode(svc)!=115;
        }
        static boolean holdInitial(Object svc,boolean screen) {
            if(!screen&&resumeOnly()) {
                ResumeIntent audio;
                synchronized(AutoCarPlay.class) { audio=liveService==svc?activeResume:pendingResume; }
                return Bridge.sUsb||userSelected()||!propOn(ops,PROP_AUTOPLAY)
                        ||!resumeAllowed(audio)||ops.vehicleAudioMode(svc)!=115;
            }
            if(Bridge.sUsb||userSelected())return false;
            String peer=currentPeer();
            ResumeIntent intent;
            synchronized(AutoCarPlay.class) {
                intent=liveService==svc?activeResume:pendingResume;
                if(intent==null||!intent.matches(peer))return false;
            }
            if(hold(intent,svc,screen))return true;
            if(!screen)return false;
            // The stock remembered TAKE is a second path after an auto-entry
            // veto. Gate both initial offers for the same returning phone.
            try {
                AutoCarPlayOps o=ops;
                return !propOn(o,PROP_AUTOENTER)||!present(o.foregroundActivity(svc))
                        ||!safeGuards(o,svc,false)||!(o instanceof ScreenOps)
                        ||!((ScreenOps)o).videoSafe(svc,false)||isAaProjectionActive();
            } catch(Throwable unavailable) { return true; }
        }
        static boolean resumeStillSafe(AutoCarPlayOps o,ResumeIntent intent,Object svc,String initialTop) {
            if(intent==null)return true;
            // A frame query or Binder call can finish after a call, a camera
            // transition, another projection or a deliberate screen change.
            if(!present(initialTop)||!propOn(o,PROP_AUTOENTER)||!o.isActivated(svc)
                    ||!safeGuards(o,svc,false)||!(o instanceof ScreenOps)
                    ||!((ScreenOps)o).videoSafe(svc,false)||isAaProjectionActive())return false;
            return initialTop.equals(o.foregroundActivity(svc))&&!hold(intent,svc,true);
        }
        static void cancelTasksLocked() {
            panelChanged();
            cpSessionGen++;playDone=true;playAttempted=true;initialWindowClosed=true;screenPlayArmed=false;
            publishLocked(0);
            foregroundAtActivation=null;
            screenRecoverySent=false;
            firstFrameCancelled=false;
            firstFrameChecks=0;
        }
        static void onScreenInterrupted() {
            synchronized(AutoCarPlay.class) {
                publishLocked(sessionFacts&~SCREEN);
                firstFrameCancelled=true;
                firstFrameChecks=0;
            }
        }

        static void useOps(AutoCarPlayOps custom) {
            stopAppearanceWatch(null);
            synchronized(AutoCarPlay.class) {
                cpSessionGen++;
                sessionFacts=0;
                playDone=false;
                playAttempted=false;
                initialWindowClosed=false;
                screenPlayArmed=false;
                liveService=null;liveTransport=-1;liveOwnerGeneration=-1L;livePeer=null;
                foregroundAtActivation=null;screenRecoverySent=false;firstFrameCancelled=false;firstFrameChecks=0;
                snapshot=null;pendingResume=null;activeResume=null;
                ops=custom==null?DEFAULT_OPS:custom;
            }
        }
        static boolean propOn(AutoCarPlayOps o,String key) {
            if("0".equals(o.prop(key)))return false;
            return true;
        }
        static int blockedBy(AutoCarPlayOps o,Object svc,boolean checkSoundSettings) {
            if(svc==null||o.isTearingDown())return 8;
            if(o.isPowerOff(svc)||!o.isScreenOn(svc))return 6;
            if(o.isRearViewOn(svc))return 5;
            if(o.getPhoneCall(svc)!=0||o.getCallStatus(svc)!=0)return 4;
            if(o.isSiri(svc)||o.isVuiActive(svc))return 7;
            return checkSoundSettings&&o.isSoundSettingsFocused(svc)?8:0;
        }
        static boolean safeGuards(AutoCarPlayOps o,Object svc,boolean checkSoundSettings) {
            return blockedBy(o,svc,checkSoundSettings)==0;
        }
        static void observeFront(Object svc,long gen) {
            try {
                synchronized(AutoCarPlay.class) { if(!currentSessionLocked(svc,gen))return; }
                if(!DIPO_ACTIVITY.equals(ops.foregroundActivity(svc)))return;
                synchronized(AutoCarPlay.class) {
                    if(currentSessionLocked(svc,gen))WirelessPolicy.trace(12,gen,10);
                }
            } catch(Throwable unavailable) { }
        }
        static boolean allowAutoEnterInit(Object svc) {
            try {
                AutoCarPlayOps o=ops;
                if(!propOn(o,PROP_AUTOENTER))return false;
                return safeGuards(o,svc,false)&&!holdInitial(svc,true);
            } catch(Throwable error) { return false; }
        }
        static boolean allowAutoPlayInit(Object svc) {
            try {
                AutoCarPlayOps o=ops;
                if(!propOn(o,PROP_AUTOPLAY))return false;
                return safeGuards(o,svc,true)&&!holdInitial(svc,false);
            } catch(Throwable error) { return false; }
        }
        static void onFinalized() {
            clearInitialNightMode();
            synchronized(AutoCarPlay.class) {
                cancelTasksLocked();
                liveService=null;liveTransport=-1;liveOwnerGeneration=-1L;livePeer=null;snapshot=null;pendingResume=null;activeResume=null;
            }
        }
        static void onActivated(Object svc,int transport) {
            if(svc==null)return;
            DanpungProjectionOwner owner=current;
            long ownerGen=owner==null?-1L:owner.generation;
            Object ownerId=owner==null?null:owner.autoOwnerId;
            java.lang.ref.WeakReference<Object> ticket=new java.lang.ref.WeakReference<Object>(svc);
            synchronized(APPEARANCE_LOCK) { pendingAppearanceActivation=ticket; }
            try {
                int cycle=transport==1?WirelessPolicy.powerCycle():0;
                AutoCarPlayOps o=ops;
                if(o.isTearingDown()) {
                    synchronized(APPEARANCE_LOCK) {
                        if(pendingAppearanceActivation!=ticket)return;
                        onFinalized();
                    }
                    o.log("cp auto arm skipped teardown");
                    return;
                }
                boolean ready=WirelessPolicy.available();
                boolean wantEnter=ready&&propOn(o,PROP_AUTOENTER);
                boolean wantPlay=ready&&propOn(o,PROP_AUTOPLAY);
                String peer=currentPeer();
                String foreground=wantEnter?o.foregroundActivity(svc):null;
                boolean explicit=userSelected();
                long gen=0L;
                boolean sameSession;
                boolean repeatedWireless;
                String policy=sysProp(PROP_APPEARANCE),override=sysProp(PROP_APPEARANCE_SET);
                synchronized(APPEARANCE_LOCK) {
                    if(pendingAppearanceActivation!=ticket)return;
                    synchronized(AutoCarPlay.class) {
                        if(owner!=current||ownerGen!=ownerGeneration())return;
                        int flags=(liveService==svc?1:0)|(liveOwnerId==ownerId?2:0)|(explicit?4:0)
                                |(pendingResume!=null&&pendingResume.matches(peer)?8:0);
                        int activation=WirelessPolicy.decide(ACTIVATION,transport,liveTransport,flags,0,
                                ownerGen,liveOwnerGeneration);
                        sameSession=activation==REPEATED_WIRELESS||activation==REPEATED_WIRED;
                        repeatedWireless=activation==REPEATED_WIRELESS;
                        if(activation<0) { wantEnter=false;wantPlay=false; }
                        if(repeatedWireless) {
                            // W() also reports "already started". A second notification must
                            // not reopen a closed play window or postpone the original entry.
                            if(livePeer==null)livePeer=peer;
                            if(sessionFacts!=0)publishLocked(sessionFacts);
                        } else {
                            if(!sameSession) {
                                screenRecoverySent=false;
                                firstFrameCancelled=false;
                                firstFrameChecks=FIRST_FRAME_MAX_CHECKS;
                                foregroundAtActivation=foreground;
                            }
                            activeResume=activation==RESUME?pendingResume:null;
                            pendingResume=null;snapshot=null;liveService=svc;liveTransport=transport;livePeer=peer;
                            liveOwnerId=ownerId;liveOwnerGeneration=ownerGen;
                            gen=++cpSessionGen;
                            sessionPower=cycle;
                            sessionFacts=0;
                            publishLocked(ACTIVE|(transport==1?WIRELESS:transport==0?WIRED:0));
                        if(activeResume!=null)WirelessPolicy.trace(12,gen,2);
                        if(!wantEnter)WirelessPolicy.trace(12,gen,3);
                        if(DIPO_ACTIVITY.equals(foreground))WirelessPolicy.trace(12,gen,10);
                            mainRequested=false;
                            if(wantPlay) { playDone=false;initialWindowClosed=false; }
                            else { playDone=true;initialWindowClosed=true; }
                            playAttempted=false;
                            screenPlayArmed=false;
                        }
                    }
                    if(sameSession)clearInitialNightModePreArmed(svc);
                    else armInitialNightModeOnActivated(svc);
                    startAppearanceWatchLocked(svc,policy,override);
                    pendingAppearanceActivation=null;
                }
                if(repeatedWireless)return;
                if(wantEnter)o.postDelayed(new AutoCarPlayTask(STAGE_ENTER,svc,gen),ENTER_FALLBACK_MS);
                if(wantPlay)o.postDelayed(new AutoCarPlayTask(STAGE_PLAY,svc,gen),PLAY_DELAY_ACTIVATED_MS);
                o.log("cp auto arm gen="+gen+" tr="+transport+" enter="+(wantEnter?1:0)+" play="+(wantPlay?1:0));
            } catch(Throwable error) { }
            finally {
                synchronized(APPEARANCE_LOCK) {
                    if(pendingAppearanceActivation==ticket)pendingAppearanceActivation=null;
                }
            }
        }
        static void onScreenEnabled(Object svc) {
            try {
                if(svc==null||!WirelessPolicy.available())return;
                long gen;
                synchronized(AutoCarPlay.class) {
                    gen=cpSessionGen;
                    if(!currentSessionLocked(svc,gen))return;
                    if((sessionFacts&ACTIVE)!=0)publishLocked(sessionFacts|SCREEN);
                    if(playWindowLocked(0,false)!=ALLOW)return;
                }
                AutoCarPlayOps o=ops;
                if(o.isTearingDown())return;
                if(!propOn(o,PROP_AUTOPLAY))return;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen)||playWindowLocked(0,false)!=ALLOW)return;
                    screenPlayArmed=true;
                }
                o.postDelayed(new AutoCarPlayTask(STAGE_PLAY_SCREEN,svc,gen),PLAY_DELAY_SCREEN_MS);
                o.log("cp auto screen_en gen="+gen);
            } catch(Throwable error) { }
        }
        static void runEnter(Object svc,long gen) {
            try {
                AutoCarPlayOps o=ops;
                ResumeIntent intent;
                String initialTop;
                boolean wireless;
                long ownerGen;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen)||firstFrameCancelled)return;
                    intent=activeResume;
                    initialTop=foregroundAtActivation;
                    wireless=liveTransport==1;
                    ownerGen=liveOwnerGeneration;
                }
                if(!propOn(o,PROP_AUTOENTER))return;
                if(o.isTearingDown()) {
                    o.log("cp auto enter teardown gen="+gen);
                    return;
                }
                int guard=o.isActivated(svc)?blockedBy(o,svc,false):13;
                if(guard!=0) {
                    WirelessPolicy.trace(12,gen,guard);
                    o.log("cp auto enter blocked gen="+gen);
                    return;
                }
                if((o instanceof ScreenOps)&&!((ScreenOps)o).videoSafe(svc,false)) {
                    WirelessPolicy.trace(12,gen,8);
                    o.log("cp auto enter unsafe_video gen="+gen);
                    return;
                }
                if(hold(intent,svc,true)) {
                    WirelessPolicy.trace(12,gen,8);
                    o.log("cp recovery hold screen");
                    return;
                }
                String top=o.foregroundActivity(svc);
                // V039 getScreen() is the negotiated screen owner. The receiver can
                // already own frames while its Activity has never been presented.
                if(wireless&&initialTop!=null&&top!=null&&!initialTop.equals(top)&&!DIPO_ACTIVITY.equals(top)) {
                    o.log("cp auto enter blocked gen="+gen);
                    return;
                }
                int screen=o.getScreen(svc);
                if(screen<0) {
                    o.log("cp auto enter screen_err gen="+gen);
                    return;
                }
                if(wireless&&(ownerGen<0||ownerGeneration()!=ownerGen||(isAaProjectionActive()&&!userSelected()))) {
                    o.log("cp auto enter blocked gen="+gen);
                    return;
                }
                boolean ownsScreen=screen==1;
                if(ownsScreen) {
                    if(DIPO_ACTIVITY.equals(top)) {
                        WirelessPolicy.trace(12,gen,10);
                        o.log("cp auto enter already_fg gen="+gen);
                        return;
                    }
                    if(!present(top)||!present(initialTop)||!wireless) {
                        o.log("cp auto enter blocked gen="+gen);
                        return;
                    }
                    // The mode says who owns the resource, not whether a video body
                    // completed. This is only the background-Activity recovery path.
                    // Stock initial activation and explicit selection do not wait for frames.
                    ScreenSample s=o instanceof ScreenOps?((ScreenOps)o).video(ownerGen):null;
                    int frame=firstFrame(s);
                    if(frame!=FRAME_READY) {
                        boolean again=false;
                        boolean retryable=(o instanceof ScreenOps) && frame==FRAME_WAIT;
                        synchronized(AutoCarPlay.class) {
                            if(gen==cpSessionGen && liveService==svc && !firstFrameCancelled
                                    && firstFrameChecks>0 && !screenRecoverySent && retryable) {
                                firstFrameChecks--; again=true;
                            }
                        }
                        if(again)o.postDelayed(new AutoCarPlayTask(STAGE_FIRST_FRAME_RETRY,svc,gen),FIRST_FRAME_RETRY_MS);
                        return;
                    }
                    if(!((ScreenOps)o).videoSafe(svc,false))return;
                    ScreenSample last=((ScreenOps)o).video(ownerGen);
                    if(last==null) {
                        boolean again=false;
                        synchronized(AutoCarPlay.class) {
                            if(gen==cpSessionGen && liveService==svc && !firstFrameCancelled
                                    && firstFrameChecks>0 && !screenRecoverySent) {
                                firstFrameChecks--; again=true;
                            }
                        }
                        if(again)o.postDelayed(new AutoCarPlayTask(STAGE_FIRST_FRAME_RETRY,svc,gen),FIRST_FRAME_RETRY_MS);
                        return;
                    }
                    if(last.offer!=s.offer || last.stream!=s.stream || firstFrame(last)!=FRAME_READY)
                        return;
                }
                if(!resumeStillSafe(o,intent,svc,initialTop))return;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen)||firstFrameCancelled)return;
                    if(wireless&&(ownerGen<0||ownerGeneration()!=ownerGen))return;
                    if(ownsScreen) {
                        if(screenRecoverySent)return;
                        screenRecoverySent=true;
                    }
                }
                if(!autoAllowed(svc,gen))return;
                WirelessPolicy.trace(12,gen,9);
                o.startDipoActivity(svc,0);
                o.log("cp auto enter fallback Z(0) gen="+gen);
            } catch(Throwable error) { }
        }
        /** Dedicated background first-frame waiter: never falls through to initial entry on screen ownership loss or interrupt. */
        static void runFirstFrameRetry(Object svc,long gen) {
            try {
                AutoCarPlayOps o=ops;
                ResumeIntent intent;
                String initialTop;
                boolean wireless;
                long ownerGen;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen)||liveTransport!=1
                            ||firstFrameCancelled||screenRecoverySent) {
                        if(gen==cpSessionGen)firstFrameChecks=0;
                        return;
                    }
                    intent=activeResume;
                    initialTop=foregroundAtActivation;
                    wireless=liveTransport==1;
                    ownerGen=liveOwnerGeneration;
                }
                if(!wireless||!(o instanceof ScreenOps)||!propOn(o,PROP_AUTOENTER)||o.isTearingDown()
                        ||!o.isActivated(svc)||!safeGuards(o,svc,false)
                        ||!((ScreenOps)o).videoSafe(svc,false)||hold(intent,svc,true)
                        ||ownerGen<0||ownerGeneration()!=ownerGen
                        ||(isAaProjectionActive()&&!userSelected())) {
                    synchronized(AutoCarPlay.class) {
                        if(gen==cpSessionGen) { firstFrameCancelled=true;firstFrameChecks=0; }
                    }
                    o.log("cp auto first_frame_retry blocked gen="+gen);
                    return;
                }
                if(o.getScreen(svc)!=1) {
                    synchronized(AutoCarPlay.class) {
                        if(gen==cpSessionGen) { firstFrameCancelled=true;firstFrameChecks=0; }
                    }
                    o.log("cp auto first_frame_retry lost_screen gen="+gen);
                    return;
                }
                String top=o.foregroundActivity(svc);
                if(!present(top)||!present(initialTop)||DIPO_ACTIVITY.equals(top)||!initialTop.equals(top)) {
                    synchronized(AutoCarPlay.class) {
                        if(gen==cpSessionGen) { firstFrameCancelled=true;firstFrameChecks=0; }
                    }
                    o.log("cp auto first_frame_retry fg_changed gen="+gen);
                    return;
                }
                ScreenSample s=((ScreenOps)o).video(ownerGen);
                int frame=firstFrame(s);
                if(frame!=FRAME_READY) {
                    boolean retryable=frame==FRAME_WAIT;
                    boolean again=false;
                    synchronized(AutoCarPlay.class) {
                        if(gen==cpSessionGen&&liveService==svc&&!firstFrameCancelled&&!screenRecoverySent) {
                            if(retryable&&firstFrameChecks>0) {
                                firstFrameChecks--;again=true;
                            } else {
                                firstFrameChecks=0;
                                if(!retryable)firstFrameCancelled=true;
                            }
                        }
                    }
                    if(again)o.postDelayed(new AutoCarPlayTask(STAGE_FIRST_FRAME_RETRY,svc,gen),FIRST_FRAME_RETRY_MS);
                    return;
                }
                if(!((ScreenOps)o).videoSafe(svc,false)||o.getScreen(svc)!=1) {
                    synchronized(AutoCarPlay.class) {
                        if(gen==cpSessionGen) { firstFrameCancelled=true;firstFrameChecks=0; }
                    }
                    return;
                }
                ScreenSample last=((ScreenOps)o).video(ownerGen);
                if(last==null) {
                    boolean again=false;
                    synchronized(AutoCarPlay.class) {
                        if(gen==cpSessionGen&&liveService==svc&&!firstFrameCancelled
                                &&!screenRecoverySent&&firstFrameChecks>0) {
                            firstFrameChecks--;again=true;
                        } else if(gen==cpSessionGen) {
                            firstFrameChecks=0;
                        }
                    }
                    if(again)o.postDelayed(new AutoCarPlayTask(STAGE_FIRST_FRAME_RETRY,svc,gen),FIRST_FRAME_RETRY_MS);
                    return;
                }
                if(last.offer!=s.offer || last.stream!=s.stream || firstFrame(last)!=FRAME_READY) {
                    synchronized(AutoCarPlay.class) {
                        if(gen==cpSessionGen) { firstFrameCancelled=true;firstFrameChecks=0; }
                    }
                    return;
                }
                if(!resumeStillSafe(o,intent,svc,initialTop))return;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen)||firstFrameCancelled||screenRecoverySent)return;
                    screenRecoverySent=true;
                    firstFrameChecks=0;
                }
                if(!autoAllowed(svc,gen))return;
                WirelessPolicy.trace(12,gen,9);
                o.startDipoActivity(svc,0);
                o.log("cp auto enter fallback Z(0) gen="+gen);
            } catch(Throwable error) { }
        }
        // Focus and MainAudio can return after a call, camera or source switch.
        // Once an attempt has started, do not reopen its window after a veto.
        static boolean continuePlay(AutoCarPlayOps o,Object svc,long gen,ResumeIntent intent) {
            if(playLive(svc,gen)&&o.isActivated(svc)&&safeGuards(o,svc,true)
                    &&propOn(o,PROP_AUTOPLAY)&&!hold(intent,svc,false)&&autoAllowed(svc,gen))return true;
            synchronized(AutoCarPlay.class) { if(gen==cpSessionGen)playDone=true; }
            return false;
        }
        static void runPlay(Object svc,long gen,int stage) {
            boolean isRetry=stage==STAGE_PLAY_RETRY;
            try {
                AutoCarPlayOps o=ops;
                ResumeIntent intent;
                boolean observeOnly;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen))return;
                    int window=playWindowLocked(stage,false);
                    observeOnly=window==OBSERVE;
                    if(observeOnly)playDone=true;
                    else if(window!=ALLOW)return;
                    intent=activeResume;
                }
                if(observeOnly) {
                    if(!o.isTearingDown()&&o.isActivated(svc))
                        observe(svc,gen,PLAYING,o.isMusicPlaying(svc)?PLAYING:0);
                    return;
                }
                if(!propOn(o,PROP_AUTOPLAY)) {
                    synchronized(AutoCarPlay.class) { if(gen==cpSessionGen) { playDone=true;initialWindowClosed=true; } }
                    return;
                }
                if(o.isTearingDown()) {
                    synchronized(AutoCarPlay.class) { if(gen==cpSessionGen) { playDone=true;initialWindowClosed=true; } }
                    o.log("cp auto play teardown gen="+gen+" retry="+(isRetry?1:0));
                    return;
                }
                if(!o.isActivated(svc)||!safeGuards(o,svc,true)) {
                    int action;
                    synchronized(AutoCarPlay.class) {
                        if(!currentSessionLocked(svc,gen))return;
                        action=playWindowLocked(stage,true);
                        if(action==CLOSE) { initialWindowClosed=true;playDone=true; }
                    }
                    if(action==DEFER) {
                        // Yield to the +1500ms initial activated window without consuming the play right.
                        o.log("cp auto play deferred_screen gen="+gen);
                        return;
                    }
                    // End of initial window (+1500ms) or retry blocked -> close initial window cleanly.
                    if(action==CLOSE)o.log("cp auto play blocked gen="+gen+" retry="+(isRetry?1:0));
                    return;
                }
                if(hold(intent,svc,false)) {
                    synchronized(AutoCarPlay.class) { if(gen==cpSessionGen) { playDone=true;initialWindowClosed=true; } }
                    o.log(intent==null?"cp recovery hold unknown":intent.playing?
                            "cp recovery hold vehicle audio mode="+modeCode(o.vehicleAudioMode(svc)):"cp recovery hold paused");
                    return;
                }
                if(!isRetry) {
                    synchronized(AutoCarPlay.class) {
                        if(!currentSessionLocked(svc,gen)||playWindowLocked(stage,false)!=ALLOW)return;
                        playAttempted=true;
                        initialWindowClosed=true;
                    }
                }
                // Already playing with main audio -> strict NO-OP (never pause or interrupt).
                boolean playing=o.isMusicPlaying(svc);
                observe(svc,gen,PLAYING,playing?PLAYING:0);
                int action=mainAction(false,playing?o.getMainAudio(svc):-1,playing,false);
                if(action==ALREADY_PLAYING) {
                    synchronized(AutoCarPlay.class) { if(gen==cpSessionGen)playDone=true; }
                    o.log("cp auto play noop_playing gen="+gen+" retry="+(isRetry?1:0));
                    return;
                }
                if(action!=FOCUS||!playLive(svc,gen)||!autoAllowed(svc,gen))return;
                boolean focused=o.acquireAudioFocusAndMicom(svc);
                observe(svc,gen,AUDIO_FOCUS,focused?AUDIO_FOCUS:0);
                if(!continuePlay(o,svc,gen,intent))return;
                if(focused) {
                    boolean tookMain=false;
                    int main=o.getMainAudio(svc);
                    synchronized(AutoCarPlay.class) {
                        if(!currentSessionLocked(svc,gen)||playDone)return;
                        action=mainAction(true,main,false,mainRequested);
                        if(action==REQUEST_MAIN) { mainRequested=true;tookMain=true; }
                    }
                    if(tookMain) {
                        if(!autoAllowed(svc,gen))return;
                        o.requestMainAudio(svc);
                        if(!continuePlay(o,svc,gen,intent))return;
                        main=o.getMainAudio(svc);
                        action=mainAction(true,main,false,true);
                    }
                    if(!playLive(svc,gen))return;
                    if(action==PLAY&&!o.isTearingDown()&&!hold(intent,svc,false)) {
                        boolean nowPlaying=o.isMusicPlaying(svc);
                        observe(svc,gen,PLAYING,nowPlaying?PLAYING:0);
                        if(!nowPlaying&&playLive(svc,gen)&&autoAllowed(svc,gen)) {
                            o.playExplicit(svc);
                            observe(svc,gen,REQUESTED,REQUESTED);
                            o.log("cp auto play sent gen="+gen+" retry="+(isRetry?1:0)+" main="+(tookMain?1:0));
                        }
                    }
                } else {
                    o.log("cp auto play focus_denied gen="+gen+" retry="+(isRetry?1:0));
                }
                if(!isRetry) {
                    if(o.isTearingDown()) {
                        synchronized(AutoCarPlay.class) { if(gen==cpSessionGen)playDone=true; }
                        return;
                    }
                    if(playLive(svc,gen))o.postDelayed(new AutoCarPlayTask(STAGE_PLAY_RETRY,svc,gen),PLAY_RETRY_DELAY_MS);
                } else {
                    synchronized(AutoCarPlay.class) { if(gen==cpSessionGen)playDone=true; }
                }
            } catch(Throwable error) { }
        }
    }
}
