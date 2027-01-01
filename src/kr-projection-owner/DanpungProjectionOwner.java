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
import static kr.danpung.usbexisting.WirelessPolicy.bits;

public final class DanpungProjectionOwner extends IPPActionListener.Stub {
    static final String TAG="DanpungPPOwner";
     
     
     
     
     
    static final String BRIDGE_GATE_KEY="persist.danpung.owner.r4bridge";
     
    static volatile boolean btAttachPending;
    static volatile long btAttachPendingAt;
    static volatile DanpungProjectionOwner current;
    static final Actions actions=new Actions();
    static final int BIND_NONE=0;
    static final int BIND_IN_FLIGHT=1;
    static final int BIND_CONFIRMED=2;
    static final int BIND_UNKNOWN=3;
    // Test-visible limit for the PP service contract. Rust owns both retry gates.
    static final long END_MAX_TRIES=4L;
    static final int OP_END_RETRY=19;
    static final int OP_RECHECK_FINALIZE=20;
    static final int OP_THEME_BOOTSTRAP_FAIL=21;
    static final int OP_THEME_GUARD_TRIPPED=22;
    static final int OP_RETURN_SPP=23;
    static final int DIPO_CONN_UNKNOWN=-1;
    /** Host test seam (-1 uses System.nanoTime()). */
    static volatile long testMonoNs=-1L;
    final CarPlayService service;
    // The callback threads, service and title never leave DiPO. The native
    // record holds the requested key, ACK bits, session generation and clock.
    private final int[] hud=new int[6];
    private Object hudDipo;
    private String hudPrevious;
    private Thread hudDispatch,hudPress,hudRelease;
    final Handler worker;
    final BondReceiver bonds;
    final UserProfileManager profile;
    volatile IPPManager manager;
    volatile long managerBindGen=-1L;
    private boolean registeringReceiver,receiverRegistered;
    // Written under the owner monitor. Delayed UI/audio work must be able to check
    // the generation without taking that monitor while holding AutoCarPlay.class.
    volatile long generation;
    final Object autoOwnerId=new Object();
    long selectedAutoGeneration=-1L;
    boolean closing;
    String handshake, pendingHandshake;
    volatile int[] queueToken=new int[0];
    // The queue token of the one BT attach that is postponed for the theme.
    private Object heldAttach;
    // Only an involuntary end of a confirmed wireless session can arm this.
    // The next bootstrap/selection replaces queueToken even before created().
    private Object returnToken;
    private boolean returnCheckPosted;
    private int wirelessCycle=-1;
    Peer active, explicitConnect, connectRequest;
    Attempt pendingAttempt, activeAttempt, deferredAttempt;
    // owner_link.rs owns the publication and profile transitions. Android
    // keeps the actual objects and the monitor, including reentrant calls.
    private static final int RELEASE = 0, CREATED = 1, SELECTED = 2, HANDSHAKE = 3,
            BOOTSTRAP = 4, UNBOUND = 5, PUBLISH = 6, READY = 7, ATTEMPT = 8, CONFIRM = 9,
            ACCEPTED_END = 10, FAILED_END = 11, END_RETRY = 12, ABANDON = 13, CLOSED = 14;
    private static final int ADOPT=24, START=25, WIRE_END=26, RELEASE_SESSION=27, DRAIN=28,
            CARRY=29, DETACH=30, LAUNCH=31, REQUEST_STOP=32, CANCEL_STOP=33, DROP_ATTACH=34,
            RETIRE=35, FALLBACK=36, SELECTION=37, RELEASE_PLAN=40;
    static final int SEEN=1, STARTED=2, WIRED=4, FINALIZED=8, OWED=16, WIRE_EPOCH=32,
            POSTED=64, STOPPING=128, ATTACH_ENDED=512;
    private final int[] link = {-1,-1,-1,-1,0,0,0,0,0,0,0,0,0,0,0,0,0};
    boolean has(int facts) { return (link[12]&facts)!=0; }
    private long attachedAt() { return ((long)link[16]<<32)|(link[15]&0xffffffffL); }
    void requestStopLocked() { phase(REQUEST_STOP,0,0,0); }

    // Read owner_link::Link under the owner monitor. In particular, an
    // unacknowledged read-back (word 7) is not a confirmed publication.
    int sessionOriginUser() { return link[0]; }
    boolean status3Attempted() { return link[5]!=0; }
    boolean status3Confirmed() { return link[6]!=0; }
    long confirmedBindGen() { return ((long)link[3]<<32)|(link[2]&0xffffffffL); }
    long currentEndTries() { return ((long)link[9]<<32)|(link[8]&0xffffffffL); }
    private int phase(int event,int flags,int profileId,long bind) {
        long result=WirelessPolicy.evaluate(66,event,flags,profileId,link,bind,managerBindGen);
        return result<0 && event<ADOPT ? 0 : (int)result;
    }

    // The array identity is the Handler ticket. Starting the same owner
    // again retires already-dequeued checks without losing retirement time.
    private int[] ending=new int[4];

    private int endStep(int event,int status,int facts,long now) {
        return (int)WirelessPolicy.evaluate(815,event,sessionStateLocked(),facts,ending,status,now);
    }
    private void resetEndLocked(int event) {
        if(event<0) { ending=new int[4];return; }
        ending=ending.clone();
        if(endStep(event,0,0,0)<0)ending=new int[4];
    }
    private int endFacts() {
        return bits(has(STOPPING)||stopPeer!=null||cancelTarget!=null,
                "1".equals(sysProp(PROP_CP_STOPPING)),
                active!=null&&present(active.deviceId)&&controllers.containsKey(active.deviceId))<<5;
    }
    final java.util.ArrayList<SessionSlot> retiring=new java.util.ArrayList<SessionSlot>();
    final java.util.ArrayList<OwedEnd> owedEnds=new java.util.ArrayList<OwedEnd>();
    private int[] currentRetry,owedRetry;
     
    Peer endSubmitting;
     
    Peer cancelTarget;
     
    Peer fallback;
     
    Held held;
     
    long finals;
     
     
     
    Peer blockedEnded;
    /** Worker thread only: the last silent publish line, so a repeat of it stays quiet. */
    private final int[] quietLine = new int[27];
     
    // The three numbers are an opaque receipt owned by d-wireless. Android
    // keeps the array identity for outstanding Handler callbacks.
    volatile int[] stopReceipt=new int[3];
    /** Who asked for a native end, as written in cpstop v=2. A session that ends without a cpstop row was ended by the
     * phone, the link or stock. Theme recovery and leftover attaches detach Bluetooth only and keep their own events. */
    static final int WHY_REQUESTED=1, WHY_UNPAIRED=2, WHY_REFUSED_SESSION=3, WHY_CANCELLED_LATE=4, WHY_BLOCKED_RETURNED=5,
            WHY_AA_AT_DETAILS=6, WHY_AA_AT_START=7, WHY_WIRED_SWITCH=8;
    static final int STOP_DIPO_MSG=0x1c;
    Peer stopPeer;
    long stopGen,stopBind=-1L,stopAt;
    // Kept after the retries end: their last line is written outside the monitor.
    int stopWhy;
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
        final Peer peer;
        long binding=-1L;
        Object detachTicket,sppLoss;
        String detachAddress;
        Long early;
        Attempt(Peer peer){this.peer=peer;}
        void dropped(){early=null;sppLoss=new Object();}
        int proof(Object before,Object bt,boolean connected,long now) {
            return WirelessPolicy.decide(658,bits(before==sppLoss,bt!=null,connected,early!=null),
                    0,0,0,now,early==null?0L:early.longValue());
        }
    }
    // Freeze the end decision at retirement. The original transport and peer
    // cannot be inferred from the replacement session during a late callback.
    static final class SessionSlot {
        final long generation, retiredAtNs, binding;
        final int transport, end;
        final Peer peer;
        final boolean started, stopping;
        SessionSlot(DanpungProjectionOwner o,long now) {
            generation=o.generation;retiredAtNs=now;binding=o.confirmedBindGen();
            peer=o.active;
            int snapshot=o.phase(41,peer==null?0:1,0,0);
            transport=snapshot<0?-1:snapshot&1;
            started=(snapshot&2)!=0;stopping=(snapshot&4)!=0;
            end=snapshot>>3;
        }
    }
    static final class OwedEnd {
        final Peer peer;
        final long binding;
        final int[] state;
        OwedEnd(Peer peer,int plan,long tries,long binding) {
            this.binding=binding;
            this.peer=peer;
            state=new int[]{(int)tries,plan-1,0};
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
        Peer rebind(long gen) { return new Peer(address,deviceId,mac,name,user,gen,learned); }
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
        String mode=sysProp("persist.danpung.log");
        boolean empty=mode.isEmpty();
        return WirelessPolicy.decide(864,bits(empty,"1".equals(mode),
                empty&&"1".equals(sysProp("persist.danpung.lane.log"))))==1;
    }
    private static void record(int topic,int... fields) {
        String line=WirelessPolicy.line(topic,fields);
        if(line!=null)Log.i(TAG,line);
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
     
    private static int transportFacts() {
        return bits(Bridge.sUsb,Bridge.sSession,Bridge.sCpClient,Bridge.sCpWireless);
    }

    public static boolean skipWirelessUsbReset() {
        DanpungProjectionOwner owner=current;
        int state=0,peer=0;
        if(owner!=null)synchronized(owner) {
            state=owner.sessionStateLocked();
            peer=owner.active==null?0:1;
        }
        boolean skip=WirelessPolicy.decide(820,transportFacts(),state,peer)==1;
        if(skip)log("cp skip wireless resetUSB");
        return skip;
    }

    /** Build-only policy. Disabled builds omit the OEM g(Z)Z edit, all
     * timestamp updates and this class from the installed DEX. */
    public static final class BtRetention {
        static final boolean RETAIN_BT = false;
        static volatile long wirelessEndNs = -1L;

        private BtRetention() {}

        static boolean eligible(boolean wireless, boolean usb, long end, long now) {
            return WirelessPolicy.decide(739,wireless?1:0,usb?1:0,0,0,now,end)==1;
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
    static final String FRESH_BOND_AA_LINE="cp fresh bond attach allowed during aa";
    /** One-shot approval {address, user, time}: cleared by expiry, stop, BOND_NONE, another phone's explicit tap or
     * its connected post. Plain fields, so the DiPO DEX gains no class. */
    String freshBondAddr;
    int freshBondUser=-1;
    long freshBondAtNs;
    void clearFreshBondLocked() { freshBondAddr=null;freshBondUser=-1;freshBondAtNs=0L; }
    /** R2 P1-1A: the last SPP bootstrap allowAuto refused, and when. Its own BONDING -> BONDED within this window
     * re-enters that bootstrap once (the BTCM connect can beat the bond broadcast, and nothing else retries it). */
    String refusedAutoAddr;
    long refusedAutoAtNs;
    int refusedAutoUser=-1;
    void noteAutoRefusedLocked(String normalized,int user) {
        refusedAutoAddr=normalized;refusedAutoUser=user;refusedAutoAtNs=monoNs();
    }
    void consumeFreshBondLocked(Peer peer) {
        if(peer!=null&&WirelessPolicy.decide(656,3,bits(same(freshBondAddr,peer.address),
                freshBondUser==peer.user))==1)clearFreshBondLocked();
    }
    boolean freshBondApprovedLocked(String normalized,int user) {
        int action=WirelessPolicy.decide(909,bits(freshBondAddr!=null,closing,same(normalized,freshBondAddr)),
                user,freshBondUser,0,monoNs(),freshBondAtNs);
        if(action==2)clearFreshBondLocked();
        return action==1;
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
        if(ov>=0)return WirelessPolicy.decide(767,ov,0,0,0,0,0)==1;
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
            return st instanceof Integer&&WirelessPolicy.decide(767,((Integer)st).intValue(),0,0,0,0,0)==1;
        } catch(Throwable error) {
            gpmBinder=null;
            return false;
        }
    }
    // All reads are taken under the owner monitor. Only the relation to the
    // current peer and user crosses JNI. A Handler cannot retain permission.
    private int accessFactsLocked() {
        return bits(current==this,Bridge.sUsb,active!=null,has(STOPPING),
                has(POSTED),status3Confirmed(),Bridge.sCpClient,Bridge.sSession);
    }
    private int accessLocked(int op,long token,int detail,int extra) {
        return WirelessPolicy.decide(op,sessionStateLocked(),accessFactsLocked(),detail,extra,generation,token);
    }
    private boolean checkAaLocked(String address,int user) {
        Peer p=explicitConnect;
        return accessLocked(560,generation,bits(p!=null,p!=null&&p.user==user,
                p!=null&&same(address,p.address)),0)!=0;
    }
    static long monoNs() {
        long ov=testMonoNs;
        if(ov>=0L)return ov;
        return System.nanoTime();
    }
    private boolean hudSessionLocked() {
        return accessLocked(561,generation,0,0)==1;
    }
    public static boolean hudPlaybackActive() {
        DanpungProjectionOwner owner = current;
        if (owner == null) return false;
        synchronized (owner) { return owner.hudSessionLocked(); }
    }
    private void clearHud() {
        hudDipo=null;hudPrevious=null;
        hudDispatch=hudPress=hudRelease=null;
    }
    private int hudStep(int op,int flags,int value,int fallback) {
        int facts=flags|(bits(hudSessionLocked(),hudDipo!=null)<<5);
        int plan=(int)WirelessPolicy.evaluate(op,facts,value,fallback,hud,monoNs(),generation);
        if(plan<0||(plan&8)!=0)clearHud();
        return plan<0?0:plan&7;
    }
    public static void hudNextBegin(Object dipo,String previousTitle) {
        hudRemoteBegin(dipo,previousTitle,-1);
    }
    public static void hudRemoteBegin(Object dipo,String previousTitle,int requestedKey) {
        DanpungProjectionOwner o=current;
        if(o==null)return;
        synchronized(o) {
            int plan=o.hudStep(781,bits(dipo!=null,present(previousTitle),dipo==o.hudDipo),requestedKey,0);
            if(plan==0)return;
            o.hudDipo=dipo;
            if(plan==1)o.hudPrevious=previousTitle;
            o.hudDispatch=Thread.currentThread();
            o.hudPress=o.hudRelease=null;
        }
    }
    public static void hudConsumerWorker(Thread worker,CarPlayService cp,int key,boolean down,int nextKey) {
        DanpungProjectionOwner o=owner(cp);
        if(o==null)return;
        synchronized(o) {
            if(o.hudDipo==null)return;
            int effect=o.hudStep(782,bits(o.hudDispatch==Thread.currentThread(),worker!=null,down,
                    o.hudPress!=null,o.hudRelease!=null),key,nextKey);
            if(effect==1)o.hudPress=worker;
            if(effect==2)o.hudRelease=worker;
        }
    }
    public static void hudConsumerResult(Thread worker,int result) {
        DanpungProjectionOwner o=current;
        if(o!=null&&worker!=null)synchronized(o) {
            if(o.hudDipo!=null)o.hudStep(783,bits(worker==o.hudPress,worker==o.hudRelease),result,0);
        }
    }
    public static void hudNextEnd(Object dipo,boolean completed) {
        DanpungProjectionOwner o=current;
        if(o!=null)synchronized(o) {
            if(o.hudDipo!=null&&o.hudStep(784,bits(o.hudDipo==dipo,o.hudDispatch==Thread.currentThread(),
                    completed,o.hudPress!=null,o.hudRelease!=null),0,0)==1)o.hudDispatch=null;
        }
    }
    public static boolean hudPhoneTitle(Object dipo,String title,int source) {
        DanpungProjectionOwner o=current;
        if(o==null)return false;
        synchronized(o) {
            int action=o.hudStep(785,bits(present(title),o.hudDipo==dipo,
                    o.hudPrevious!=null&&o.hudPrevious.equals(title)),source,0);
            if((action&1)!=0)o.nowTitleGen=o.generation;
            return (action&4)!=0;
        }
    }
    boolean canBufferLocked(String address,int user) {
        Attempt p=pendingAttempt;
        return p!=null && WirelessPolicy.decide(482,bits(current==this,closing,deleted.containsKey(address),
                p.peer.user==user,same(address,p.peer.address)),Integer.signum(user),1)==1;
    }
    static boolean present(String text) { return text!=null&&text.length()!=0; }
     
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
     
    private static final Object BT_ATTACH_LOCK=new Object();
    private static Object btReceipt;
    private static String attachingAddress;

    static void clearBtAttachPending() {
        synchronized(BT_ATTACH_LOCK) {
            btAttachPending=false;
            btReceipt=null;
            attachingAddress=null;
        }
    }

    public static void onSppUpAttached() {
        synchronized(BT_ATTACH_LOCK) {
            btReceipt=null;
            attachingAddress=Bridge.sAddr;
            btAttachPendingAt=monoNs();
            btAttachPending=true;
        }
        try { WirelessPolicy.trace(12,0L,1); } catch(Throwable ignored) { }
    }

    public static boolean onSppDownDetach(String addr) {
        if(addr==null)return false;
        synchronized(BT_ATTACH_LOCK) {
            if(sppLoss(addr,0))clearBtAttachPending();
        }
        DanpungProjectionOwner value=current;
        if(value!=null) {
            WirelessEnd end;
            synchronized(value) {
                if(value.pendingAttempt!=null&&same(addr,value.pendingAttempt.peer.address))value.pendingAttempt.dropped();
                if(value.activeAttempt!=null&&same(addr,value.activeAttempt.peer.address))value.activeAttempt.dropped();
                end=value.evidenceLocked(addr,false);
            }
            value.deliverEnd(end);
        }
        return sppLoss(addr,1);
    }
    private static boolean sppLoss(String addr,int step) {
        String target=Bridge.sAddr;
        int facts=transportFacts()|(bits(same(addr,target),target==null)<<4);
        return WirelessPolicy.decide(821,facts,step)==1;
    }
    private static boolean btOnly() {
        return WirelessPolicy.decide(821,transportFacts(),2)==1;
    }

    public static boolean keepSessionOnComp4Disconnect() {
        synchronized(BT_ATTACH_LOCK) {
            if(!btAttachPending)return false;
            int facts=bits(same(Bridge.sAddr,attachingAddress),btOnly());
            if(WirelessPolicy.decide(752,facts,0,0,0,monoNs(),btAttachPendingAt)!=1) {
                clearBtAttachPending();
                return false;
            }
        }
        log("cp ignored stale comp4 disconnect during pending bt attach");
        return true;
    }

    public static void onIap2Connected(int comp) {
        int action=WirelessPolicy.decide(751,comp);
        if(action==0)return;
        Object receipt;
        String addr;
        DanpungProjectionOwner owner;
        com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager btcm;
        synchronized(BT_ATTACH_LOCK) {
            clearBtAttachPending();
            if(action!=2 || !btOnly())return;
            addr=Bridge.sAddr;
            btcm=Bridge.sBtcm;
            if(addr==null || btcm==null)return;
            owner=current;
            btReceipt=receipt=new Object();
        }
        // The SPP read can re-enter this hook or finish after a disconnect.
        // Never hold a monitor across that Binder call.
        boolean up=false;
        try { up=btcm.IbtcmIsSppConnectedDevice(addr); }
        catch(Throwable unavailable) { }
        synchronized(BT_ATTACH_LOCK) {
            int facts=bits(same(addr,Bridge.sAddr),btcm==Bridge.sBtcm,
                    btReceipt==receipt && current==owner,btOnly() && !Bridge.sSession,up);
            if(btReceipt==receipt)btReceipt=null;
            if(WirelessPolicy.decide(753,facts)!=1)return;
            Bridge.sSession=true;
        }
        log("cp restored sSession on iap2 comp4 connected");
    }
    void enqueueSlotOwedEndLocked(SessionSlot slot) {
        if(slot.end>0)enqueueOwedEndLocked(new OwedEnd(slot.peer,slot.end,0L,slot.binding));
    }
    void pruneExpiredRetiringLocked(long nowNs) {
        for(int i=retiring.size()-1;i>=0;i--) {
            SessionSlot s=retiring.get(i);
            if(WirelessPolicy.decide(124,s.started?1:0,0,0,0,nowNs,s.retiredAtNs)==1) {
                retiring.remove(i);
                enqueueSlotOwedEndLocked(s);
            }
        }
    }
    void pushRetiringLocked(SessionSlot slot) {
        if(slot==null||slot.transport<0)return;
        pruneExpiredRetiringLocked(slot.retiredAtNs);
        int n=WirelessPolicy.decide(478,retiring.size());
        if(n<0)return;
        while(n-- > 0)enqueueSlotOwedEndLocked(retiring.remove(0));
        retiring.add(slot);
    }
    int sessionStateLocked() {
        return (link[12]&31)|(explicitConnect!=null?32:0)|(closing?64:0);
    }
    boolean shouldRetirePreviousLocked(long nowNs) {
        return phase(RETIRE,0,0,nowNs)==1;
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
    void retireWirelessLocked(SessionSlot slot,long now) {
        retireSlotLocked(slot);
        endStep(2,0,0,now);
    }
    private boolean relatedEndLocked(int op,Peer old,Peer peer) {
        return WirelessPolicy.decide(op,0,0,bits(old==peer,old.user==peer.user,
                same(old.address,peer.address)),0,old.generation,peer.generation)==1;
    }
    boolean hasOwedEndForLocked(Peer peer) {
        if(peer==null)return false;
        for(int i=0;i<owedEnds.size();i++) {
            Peer existing=owedEnds.get(i).peer;
            if(relatedEndLocked(568,existing,peer))return true;
        }
        return false;
    }
    void enqueueOwedEndLocked(OwedEnd entry) {
        if(entry==null||entry.peer==null||hasOwedEndForLocked(entry.peer))return;
        int n=WirelessPolicy.decide(478,owedEnds.size());
        if(n<0)return;
        while(n-- > 0)owedEnds.remove(0);
        owedEnds.add(entry);
    }
    void dropSamePeerOwedEndsLocked(Peer peer) {
        if(peer==null)return;
        for(int i=owedEnds.size()-1;i>=0;i--) {
            Peer existing=owedEnds.get(i).peer;
            if(relatedEndLocked(569,existing,peer))owedEnds.remove(i);
        }
    }
    void clearWirelessReservationsLocked() {
        pendingAttempt=null;connectRequest=null;
        activeAttempt=null;explicitConnect=null;
        deferredAttempt=null;
        fallback=null;handshake=null;pendingHandshake=null;cancelTarget=null;held=null;
        phase(RELEASE,0,0,0);
        queueToken=new int[0];
    }
    void revokePendingAttempt(Attempt attempt) {
        if(attempt==null)return;
        synchronized(this) {
            if(pendingAttempt==attempt) {
                pendingAttempt=null;
                connectRequest=null;
            }
        }
    }
    void revokePendingByPeer(Peer peer) {
        if(peer==null)return;
        synchronized(this) {
            if(pendingAttempt!=null&&pendingAttempt.peer==peer) {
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
        if(WirelessPolicy.decide(656,1,bits(closing,pendingAttempt!=null,connectRequest!=null,
                deleted.containsKey(def.peer.address)))!=1)return false;
        Peer p=def.peer;
        Peer nextPeer=p.rebind(generation);
        Attempt nextAttempt=new Attempt(nextPeer);
        pendingAttempt=nextAttempt;
        connectRequest=nextPeer;
        return true;
    }
    private void beginEpochLocked(int event,long now,int user,boolean wired) {
        cancelRouteLocked();
        generation++;
        active=null;
        currentRetry=null;
        resetEndLocked(-1);
        Peer prior=event==CREATED?explicitConnect:null;
        phase(event,bits(prior!=null,wired),prior==null?user:prior.user,now);
    }
    private Peer adoptCreatedLocked() {
        Peer previous=explicitConnect;
        int facts=bits(previous!=null,pendingHandshake!=null,previous!=null&&previous.learned,
                activeAttempt!=null,previous!=null&&blocked.containsKey(previous.key()),
                previous!=null&&deleted.containsKey(previous.address));
        int plan=phase(ADOPT,facts,0,0);
        if(plan<0||(plan&1)!=0) {
            clearWirelessReservationsLocked();
            if(BtRetention.RETAIN_BT)BtRetention.wirelessEndNs=-1L;
            return null;
        }
        pendingAttempt=null;
        connectRequest=null;
        handshake=(plan&4)!=0?previous.address:pendingHandshake;
        pendingHandshake=null;
        if((plan&2)==0)return null;
        explicitConnect=previous.rebind(generation);
        if((plan&16)!=0) {
            activeAttempt=new Attempt(explicitConnect);
            selectedAutoGeneration=generation;
        }
        return (plan&8)!=0?explicitConnect:null;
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
                    value.pushRetiringLocked(new SessionSlot(value,nowNs));
                }
                value.clearHud();
                resetCallStateCache();
                value.beginEpochLocked(CREATED,nowNs,createdUser,Bridge.sUsb);
                value.returnToken=null;
                value.wirelessCycle=cycle;
                value.bindScreenLocked(offered);
                cancelled=value.adoptCreatedLocked();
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
        int plan=phase(CARRY,bits(active!=null,endSubmitting==active),0,0);
        if(plan<=0)return false;
        enqueueOwedEndLocked(new OwedEnd(active,plan,currentEndTries(),confirmedBindGen()));
        return true;
    }
    /** Fresh CP-channel handshake only. Never consult persisted ev6LastBtId. */
    public static void handshake(String address) { attachAddress(address,false); }
    public static void bootstrap(String address) { attachAddress(address,true); }

    private static void attachAddress(String address,boolean bootstrap) {
        DanpungProjectionOwner value=current;
        if(value==null&&bootstrap)log("bootstrap silent no owner");
        String normalized=normal(address);
        if(value==null||!BluetoothAdapter.checkBluetoothAddress(normalized))return;
        int profileId=-1;
        try { profileId=value.user(); } catch(Exception ignored) { }
        synchronized(value) {
            if(current!=value)return;
            if(bootstrap)value.heldAttach=null;
            int slot=value.phase(bootstrap?BOOTSTRAP:HANDSHAKE,bits(value.closing,Bridge.sUsb),
                    profileId,bootstrap?monoNs():0);
            if(slot==0)return;
            if(bootstrap)value.queueToken=new int[0];
            if(slot==1)value.handshake=normalized;
            else {
                value.pendingHandshake=normalized;
                if(bootstrap)value.held=null;
            }
        }
    }

    public static String cpClientAddress(String fallback) {
        clearBtAttachPending();
        DanpungProjectionOwner value=current;
        String chosen=null;
        if(value!=null) {
            synchronized(value) {
                Peer peer=value.explicitConnect;
                int slot=WirelessPolicy.decide(683,bits(value.closing,peer!=null,value.active!=null,
                        value.has(FINALIZED),value.has(SEEN),present(value.handshake)),
                        0,0,0,peer==null?-1L:peer.generation,value.generation);
                if(slot==1)chosen=peer.address;
                else if(slot==2)chosen=value.active.address;
                else if(slot==3)chosen=value.handshake;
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
    public static Object queueToken() {
        DanpungProjectionOwner value=current;if(value==null)return null;
        synchronized(value) { return value.queueToken; }
    }
    public static boolean allowQueued(String address,Object token,int component) {
        DanpungProjectionOwner owner=current;
        return owner==null?token==null:owner.authorizeSpp(address,token,component,true);
    }

    // Never keep a pairing result or an AA observation across a selection or profile change.
    private boolean authorizeSpp(String source,Object token,int component,boolean queued) {
        String address=normal(source);
        Object selection;
        long gen;
        synchronized(this) {
            selection=queueToken; gen=generation;
            if (queued && token!=null && token==heldAttach) token=selection;
            if (closing || token!=null && token!=selection) return false;
        }
        try {
            int profileId=user();
            boolean bonded=paired(address);
            int aa=-1;
            for (;;) {
                int sampled=user(), plan;
                synchronized(this) {
                    int facts=bits(current==this,closing,selection==queueToken,bonded,
                            autoAllowedLocked(address,profileId),checkAaLocked(address,profileId),
                            aa==1&&freshBondApprovedLocked(address,profileId),canBufferLocked(address,profileId));
                    plan=WirelessPolicy.decide(498,facts,profileId,sampled,aa,gen,generation);
                    if (plan<=0) return false;
                    if (plan==1) return true;
                    if (plan==4) {
                        pendingAttempt.early=Long.valueOf(monoNs());
                    }
                    if (plan==5) lastBlockedPeer=address;
                    if (!queued && (plan==5 || plan==6)) noteAutoRefusedLocked(address,profileId);
                    int clear=WirelessPolicy.decide(499,plan,component,bits(queued,token!=null,
                            has(STARTED),has(SEEN),same(address,Bridge.sAddr)),aa);
                    if (clear==4) { Bridge.sSession=false;clearBtAttachPending(); }
                    if (clear==5) { Bridge.sCpClient=false;Bridge.sCpConnected=false; }
                }
                if (plan==3) { aa=isAaProjectionActive()?1:0; continue; }
                if (plan==2) { log(FRESH_BOND_AA_LINE);return true; }
                if (plan==4) log(queued?"cp early queued spp buffered while selection verifying":
                        "cp early spp buffered while selection verifying");
                if (plan==5) log(queued?"cp queued attach skipped while aa active":"cp auto attach skipped while aa active");
                return false;
            }
        } catch (Exception error) { log(queued?"queued peer unavailable":"automatic peer unavailable");return false; }
    }
    /** Bridge$2 after allowQueued. True: do not send BT_ATTACHED in this run. The same runnable is posted again while
     * the theme reply can still get ready, never a sleep, and goes through allowQueued each time. One second at most,
     * counted from the phone's arrival in bootstrap(). An attach whose phone left, or whose place a wired or native
     * session took during the wait, is dropped. Any doubt sends it at once. */
    public static boolean holdAttach(Runnable attach,String address,Object token) {
        DanpungProjectionOwner value=current;
        if(token==null)return false;
        if(value==null)return true;
        Object selection=value.queueToken;
        boolean soon=false;
        try { soon=kr.danpung.cpc.DanpungTheme.attachMayWait(); } catch(Throwable error) { log("theme unavailable"); }
        boolean held;
        long age;
        int plan;
        synchronized(value) {
            held=value.heldAttach==token;
            age=monoNs()-value.attachedAt();
            int facts=bits(held,Bridge.sSession&&same(address,Bridge.sAddr),
                    Bridge.sUsb||Bridge.sCpClient||Bridge.sCpWireless,soon,value.worker!=null);
            int proof=bits(current==value,value.closing,selection==value.queueToken,token==selection);
            plan=WirelessPolicy.decide(908,facts,proof,0,0,age,0);
            if(plan<0)return true; // superseded before dispatch
            if((plan&2)!=0){Bridge.sSession=false;clearBtAttachPending();}
            value.heldAttach=plan>=256?token:null;
        }
        if(plan>=256) {
            if((plan&4)!=0)try { Context context=Bridge.context();if(context!=null)Bridge.ensureHotspot(context); }
            catch(Throwable error) { /* the send itself tries again */ }
            if(value.worker.postDelayed(attach,plan>>>8))return true;
            synchronized(value) {
                if(current!=value||selection!=value.queueToken||value.heldAttach!=token||value.closing)return true;
                value.heldAttach=null;
            }
        }
        try { kr.danpung.cpc.DanpungTheme.attachHeld(age/1000000L,held,(plan>>>3)&7); }
        catch(Throwable error) { log("theme unavailable"); }
        return (plan&1)!=0;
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
        Held input;int plan;
        synchronized(this) {
            input=held;
            if(input==null)return;
            plan=WirelessPolicy.decide(754,bits(input.finals==finals,has(SEEN),has(FINALIZED),active!=null),0,0,0,input.tries,0);
            if(plan<=0)return;
            held=null;
            if(plan==1)return;
            if(plan==2)input.tries++;
        }
        if(plan!=2) { log("details silent 12");return; }
        attribute(input);
    }
    private String detailAddressLocked(String id) {
        Peer p=cancelTarget, old=blockedEnded;
        int source=WirelessPolicy.decide(496,bits(present(handshake),p!=null&&p.learned,
                p!=null&&same(id,p.deviceId),old!=null&&same(id,old.deviceId)));
        return source==1?handshake:source==2?p.address:source==3?old.address:null;
    }
    private static int comparePeer(Peer peer,int user,String address,String id) {
        return peer==null?0:1|(bits(peer.user==user,same(address,peer.address),
                peer.learned,same(id,peer.deviceId))<<1);
    }
    private int detailPlanLocked(Held input,String address,long token,int profileId,int after,int aa) {
        String key=profileId+":"+address;
        Peer learned=known.get(key);
        boolean foreign=false;
        for(Peer other:known.values()) {
            if(other.user==profileId&&!same(other.address,address)&&same(input.deviceId,other.deviceId)) {
                foreign=true;break;
            }
        }
        int gate=bits(has(WIRED)||Bridge.sUsb,input.finals==finals,same(address,detailAddressLocked(input.deviceId)),
                after==profileId,sessionOriginUser()<0||sessionOriginUser()==profileId,
                deleted.containsKey(address),active!=null,
                learned!=null&&present(learned.deviceId)&&!same(input.deviceId,learned.deviceId));
        int identity=comparePeer(explicitConnect,profileId,address,input.deviceId)
                |(comparePeer(cancelTarget,profileId,address,input.deviceId)<<5)
                |(bits(blocked.containsKey(key),foreign)<<10);
        int proof=bits(aa>=0,aa==1,aa==1&&freshBondApprovedLocked(normal(address),profileId),current==this);
        return WirelessPolicy.decide(497,sessionStateLocked(),gate,identity,proof,generation,token);
    }

    void attribute(Held input) {
        try {
            long token;
            String address;boolean created;
            synchronized(this) {
                if(has(WIRED)||Bridge.sUsb) { held=null;return; }
                created=has(SEEN);
                token=generation;
                address=detailAddressLocked(input.deviceId);
            }
            int profileId=created?user():-1;
            int first=bits(created,present(address),profileId>=0&&present(address)&&paired(address));
            int reason=WirelessPolicy.decide(829,first,profileId);
            if(reason!=0) { hold(input,"details silent "+reason);return; }
            String name=input.bytes==null?input.model:new String(input.bytes,"UTF-8");
            int aa=-1,plan;
            Peer ending=null;
            for(;;) {
                int after=user();
                synchronized(this) {
                    int action=detailPlanLocked(input,address,token,profileId,after,aa);
                    if(action<0)return;
                    plan=action&31;
                    if(plan!=3) {
                        if((action&32)!=0)active=new Peer(address,input.deviceId,input.mac,name,profileId,token,(action&64)!=0);
                        if((action&128)!=0){blocked.put(active.key(),Boolean.TRUE);cancelTarget=null;}
                        if((action&256)!=0)ending=active;
                        if((action&512)!=0)selectedAutoGeneration=token;
                        if((action&1024)!=0){aaSuppressedGen=token;lastBlockedPeer=normal(address);}
                        if((action&2048)!=0)held=null;
                        break;
                    }
                }
                if(aa>=0)return;
                aa=isAaProjectionActive()?1:0;
            }
            if(ending!=null) {
                log(plan==2?"cp blocked peer reconnected unsolicited; ending native session":"r4 cancelled explicit target started late; ending its native session");
                postStop(3,ending,plan==2?WHY_BLOCKED_RETURNED:WHY_CANCELLED_LATE);
            } else if(plan==5) {
                log("cp unsolicited wireless details skipped while aa active");postStop(18,null,WHY_AA_AT_DETAILS);
            } else if(plan==0||plan==4) {
                if(plan==4)log(FRESH_BOND_AA_LINE);
                post(0,null);
            } else if(plan==14)log("r4 native identity belongs to another learned phone; session not attributed");
            else if(plan==15)log("r4 native identity differs from learned peer; session not attributed");
            else if(plan!=16)log("details silent "+(plan>0&&plan<=13?plan:7));
        } catch(Exception error) { hold(input,"details unavailable"); }
    }
    public static void started(CarPlayService cp,int transport) {
        DanpungProjectionOwner value=owner(cp);
        long token=0L;
        int start=0,profile=0;
        synchronized(THEME_LIFECYCLE) {
            if(value==null) {
                if(current!=null)return;
                ownerlessThemeEpoch=new Object();
            } else synchronized(value) {
                if(value.closing||current!=value)return;
                start=value.phase(START,bits(value.explicitConnect!=null,value.stopPeer!=null,
                        value.subscription!=null||value.requestedSubscription!=null),transport,0);
                if(start<0)return;
                value.themeEpoch=new Object();
                token=value.generation;
                value.resetEndLocked(0);
                if((start&1)!=0) {
                    profile=value.themeProfile.start(token,mapDiagProfile());
                    value.cancelWiredClearRetryLocked();
                    value.startedAt=System.nanoTime();
                } else {
                    if((start&8)!=0)value.cancelRouteLocked();
                    value.active=null;
                    value.clearWirelessReservationsLocked();
                }
            }
            if(BtRetention.RETAIN_BT&&transport!=1)BtRetention.wirelessEndNs=-1L;
            try { kr.danpung.cpc.DanpungTheme.started(transport); } catch(Throwable error) { log("theme unavailable"); }
        }
        if(value==null)return;
        if((start&1)!=0)emitThemeNeg(cp,token,profile);
        if((start&4)!=0)value.stopDropped();
        if((start&2)!=0&&isAaProjectionActive()) {
            int plan;
            synchronized(value) {
                int state=bits(value.status3Confirmed(),value.has(STOPPING),Bridge.sUsb,value.freshBondSessionLocked());
                plan=WirelessPolicy.decide(824,value.sessionStateLocked(),state,current==value?1:0,0,token,value.generation);
                if(plan==2)value.selectedAutoGeneration=token;
                if(plan==1) {
                    value.aaSuppressedGen=token;value.active=null;value.held=null;
                    if(present(value.handshake))value.lastBlockedPeer=value.handshake;
                }
            }
            if(plan==2)log(FRESH_BOND_AA_LINE);
            if(plan==1) {
                log("cp unsolicited wireless start aborted while aa active");
                value.postStop(18,null,WHY_AA_AT_START);return;
            }
        }
        value.post(0,null);
    }
    /** Stock's onSessionFailed, before the end it causes: cpsessx ce=1. By name, as the theme class is optional. */
    static void noteThemeSessionFailed() {
        try { kr.danpung.cpc.DanpungTheme.noteSessionFailed(); }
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
        return WirelessPolicy.decide(656,2,bits(value==end.owner,
                (value==null?ownerlessThemeEpoch:value.themeEpoch)==end.epoch))==1;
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
            return raw instanceof Integer ? WirelessPolicy.decide(827,(Integer)raw) : DIPO_CONN_UNKNOWN;
        } catch(Throwable error) { return DIPO_CONN_UNKNOWN; }
    }
    boolean finalizeWiredLocked() {
        SessionSlot retired=pickRetiringLocked(0);
        int plan=phase(WIRE_END,bits(retired!=null,Bridge.sUsb,active!=null,explicitConnect!=null),0,0);
        if(plan<=0)return false;
        if(plan==1){retireSlotLocked(retired);return false;}
        if(plan==3)for(int i=retiring.size()-1;i>=0;i--) {
            if(retiring.get(i).transport==0)retiring.remove(i);
        }
        finals+=1L;held=null;
        return true;
    }
    static void clearBridgeOnSessionFailed() {
        try {
            Bridge.class.getMethod("onCpSessionFinalized",Integer.TYPE).invoke(null,Integer.valueOf(2));
        } catch(Throwable ignored) { }
    }
    // References are captured under this monitor. Binder/theme callbacks
    // may synchronously replace both the current owner and its pending stop.
    private static final class WirelessEnd {
        final long token;
        final Object epoch;
        int[] stop;
        Peer promoted;
        ThemeNegEnd theme;
        int disconnect;
        boolean detach, failed, clearNight;
        WirelessEnd(DanpungProjectionOwner owner) { token=owner.generation;epoch=owner.themeEpoch; }
    }

    private WirelessEnd evidenceLocked(String id,boolean controller) {
        int facts=bits(active!=null&&same(id,controller?active.deviceId:active.address),
                explicitConnect!=null&&same(id,controller?explicitConnect.deviceId:explicitConnect.address));
        return endStep(6,0,facts,0)==2?releaseLocked(1):null;
    }
    private WirelessEnd releaseLocked(int kind) {
        int plan=phase(RELEASE_PLAN,bits(stopPeer!=null,cancelTarget!=null,
                explicitConnect!=null&&explicitConnect.generation==generation,deferredAttempt!=null,closing),kind,0);
        if(plan<0)return null;
        WirelessEnd work=new WirelessEnd(this);
        work.disconnect=plan&1;
        work.stop=stopPeer==null?null:stopReceipt;
        work.detach=work.disconnect==1&&takeExplicitDetachLocked();
        finals+=1L;held=null;
        if((plan&2)!=0) { explicitConnect=null;activeAttempt=null;fallback=null; }
        if((plan&4)!=0&&promoteDeferredLocked())work.promoted=connectRequest;
        clearHud();
        cancelRouteLocked();
        cancelScreenLocked();
        phase(RELEASE_SESSION,plan,0,0);
        resetEndLocked(0);
        handshake=null;pendingHandshake=null;cancelTarget=null;
        endQueueLocked((plan&8)!=0);
        if(!has(OWED))work.theme=snapshotThemeNegEndLocked();
        work.failed=(plan&32)!=0;
        work.clearNight=(plan&16)==0;
        return work;
    }

    private WirelessEnd retireEndLocked(SessionSlot retired,long now) {
        WirelessEnd work=new WirelessEnd(this);
        if(retired!=null) {
            work.disconnect=retired.stopping?1:0;
            retireWirelessLocked(retired,now);
        }
        if(phase(DRAIN,hasRetiringWirelessLocked()?1:0,0,0)!=1)
            return retired==null?null:work;
        work.failed=true;
        work.theme=snapshotThemeNegEndLocked();
        if(promoteDeferredLocked())work.promoted=connectRequest;
        return work;
    }

    private void deliverEnd(WirelessEnd work) {
        if(work==null)return;
        if(work.theme!=null) {
            if(work.clearNight)clearInitialNightModeForEnd(work.theme);
            else notifyThemeClimateAllEnded(1,work.disconnect,service,work.theme,work.failed);
        }
        synchronized(this) {
            if(WirelessPolicy.decide(780,bits(current==this,closing,work.epoch==themeEpoch),
                    0,0,0,work.token,generation)!=1)return;
        }
        if(work.stop!=null&&work.stop==stopReceipt) {
            stopLine(5,-1);
            synchronized(this) { if(work.stop==stopReceipt)stopClearLocked(); }
        }
        if(work.detach)postFor(work.token,17,null);
        postFor(work.token,0,null);
        Peer peer=work.promoted;
        if(peer!=null&&!postFor(peer.generation,1,peer))revokePendingByPeer(peer);
    }

    private void endQueueLocked(boolean intentional) {
        boolean recover=active!=null && WirelessPolicy.decide(479,
                bits(intentional,status3Confirmed(),has(WIRE_EPOCH)),wirelessCycle,0,0,
                active.generation,generation)==1;
        queueToken=new int[0];
        returnToken=recover?queueToken:null;
        returnCheckPosted=false;
    }

    private boolean canReturnLocked(Peer peer,Object token) {
        if(peer==null||token==null||token!=queueToken||token!=returnToken||peer!=active)return false;
        return WirelessPolicy.decide(480,sessionStateLocked(),
                bits(connectRequest!=null,pendingAttempt!=null,deferredAttempt!=null,has(STOPPING),
                     stopPeer!=null,cancelTarget!=null),
                bits(Bridge.sSession,Bridge.sCpClient,Bridge.sCpConnected,Bridge.sCpWireless,Bridge.sUsb),
                bits(validLocked(peer.generation),Bridge.sAddr==null||same(peer.address,Bridge.sAddr)))==1
                &&autoAllowedLocked(peer.address,peer.user);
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
        int[] ticket;
        synchronized(value) {
            peer=value.active;
            ticket=value.queueToken;
            if(value.returnCheckPosted||!value.canReturnLocked(peer,ticket))return;
            value.returnCheckPosted=true;
        }
        int delay=WirelessPolicy.decide(826,1);
        if(delay<=0||value.worker==null||!value.worker.postDelayed(
                new Work(value,peer.generation,OP_RETURN_SPP,peer,0,ticket),delay)) {
            synchronized(value) { if(ticket==value.queueToken)value.returnCheckPosted=false; }
        }
    }

    private void tryReturnSpp(Peer peer,Object token) {
        try {
            int cycle;
            synchronized(this) {
                if(!canReturnLocked(peer,token))return;
                cycle=wirelessCycle;
            }
            com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager bt=Bridge.sBtcm;
            boolean up=bt!=null&&bt.IbtcmIsSppConnectedDevice(peer.address);
            if(!up)return;
            int driver=user(), observed=bits(up,paired(peer.address),isAaProjectionActive(),
                    WirelessPolicy.permitsAuto(1,cycle));
            synchronized(this) {
                if(!canReturnLocked(peer,token)||WirelessPolicy.decide(825,observed|(bt==Bridge.sBtcm?16:0),
                        driver,peer.user)!=1)return;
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
        WirelessEnd end=null;
        ThemeNegEnd wired=null;
        Object failedEpoch=value.themeEpoch;
        synchronized(value) {
            if(current!=value||value.themeEpoch!=failedEpoch)return;
            SessionSlot slot=null;
            if(!value.closing&&!value.has(WIRED)) {
                slot=value.pickRetiringLocked(1);
                if(slot==null&&!value.has(SEEN|STARTED))slot=value.pickRetiringLocked(0);
            }
            int plan=WirelessPolicy.decide(120,value.sessionStateLocked(),
                    slot==null?0:slot.transport==1?1:2);
            if(plan==1) {
                value.finals+=1L;value.held=null;
            } else if(plan==2) {
                if(value.finalizeWiredLocked())wired=value.snapshotThemeNegEndLocked();
            } else if(plan==5) {
                value.retireSlotLocked(slot);
            } else if(plan==4||plan==6) {
                end=value.retireEndLocked(plan==4?slot:null,nowNs);
            } else if(plan==3||plan==7) {
                end=value.releaseLocked(plan==3?2:3);
            }
        }
        synchronized(THEME_LIFECYCLE) {
            if(current==value&&value.themeEpoch==failedEpoch)noteThemeSessionFailed();
        }
        if(wired!=null)notifyThemeClimateAllEnded(0,-1,cp,wired,false);
        value.deliverEnd(end);
    }
    private void postEndCheck(long token,int[] ticket,int delay) {
        if(ticket==null)return;
        Work task=new Work(this,token,OP_RECHECK_FINALIZE,null,0,ticket);
        boolean queued=worker!=null&&(delay==0?worker.post(task):worker.postDelayed(task,delay));
        if(!queued)synchronized(this) {
            if(ticket==ending&&validLocked(token))resetEndLocked(1);
        }
    }
    private boolean currentCheck(long token,int[] ticket) {
        return ticket==ending&&validLocked(token)&&(ending[0]&16)!=0&&!has(FINALIZED|WIRED);
    }
    void recheckAmbiguousFinalize(long token,int[] timer) {
        int[] ticket;
        synchronized(this) {
            ticket=timer==null?ending:timer;
            if(!currentCheck(token,ticket))return;
        }
        int connStatus=dipoConnectStatusSafe();
        WirelessEnd end=null;
        int plan;
        synchronized(this) {
            if(!currentCheck(token,ticket))return;
            plan=endStep(4,connStatus,endFacts()|(timer==null?0:256),0);
            if(plan==1)end=releaseLocked(1);
        }
        if(plan>1)postEndCheck(token,ticket,plan);
        deliverEnd(end);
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
        long nowNs=monoNs();
        WirelessEnd end=null;
        long recheckGen=0L;
        int[] check=null;
        synchronized(value) {
            if(value.closing) { value.finals+=1L;value.held=null;return; }
            if(current!=value)return;
            SessionSlot retired=value.pickRetiringLocked(1);
            int facts=bits(queriedGen!=value.generation||queriedEpoch!=value.themeEpoch,
                    retired!=null,false,retired!=null&&retired.stopping,
                    retired!=null&&retired.generation>queriedGen);
            int plan=value.endStep(3,connStatus,facts|value.endFacts(),nowNs);
            if(plan==1)end=value.retireEndLocked(retired,nowNs);
            else if(plan==2) {
                check=value.ending=value.ending.clone();
                recheckGen=value.generation;
            }
            else if(plan==3)end=value.releaseLocked(4);
        }
        value.postEndCheck(recheckGen,check,0);
        value.deliverEnd(end);
    }
    public static void status(Context context,int status) {
        DanpungProjectionOwner value=current;
        if(value==null)return;
        synchronized(value) {
            value.endStep(5,status,status==0||status==5?value.endFacts():0,0);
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
            WirelessEnd end;
            synchronized(value) {
                if(value.closing)return;
                if(event==1L)value.controllers.put(key,Boolean.TRUE);
                else if(event==2L)value.controllers.remove(key);
                value.ctlSeen=true;value.ctlEvent=event;value.ctlAt=System.nanoTime();
                end=event==2L?value.evidenceLocked(id,true):null;
                if(value.stopPeer!=null&&value.stopStep(4,event==1L?1:0,0,0)==1) {
                    wake=value.stopPeer;gen=value.stopGen;
                }
            }
            value.deliverEnd(end);
            if(wake!=null&&(value.worker==null||!value.worker.post(new Work(value,gen,11,wake,0))))log("worker rejected operation");
        } catch(Throwable error) { }
    }
     
    static final Object CALL_LOCK=new Object();
    static long callSequence;
    private PhoneWatch calls, music;
    private long nowTitleGen=-1L;

    public static void callIdentified(int what) {
        DanpungProjectionOwner owner=current;
        if(owner!=null&&what==0&&Bridge.sCpClient)owner.armPhoneServices(-1L);
    }
    private void armPhoneServices(long token) {
        try {
            PhoneWatch call=null,now=null;
            int plan;
            synchronized(this) {
                int available=bits(service!=null,active!=null&&same(active.address,Bridge.sAddr),
                        calls!=null&&calls.gen==generation,music!=null&&music.gen==generation,
                        calls!=null&&calls.client,music!=null&&music.client);
                plan=WirelessPolicy.decide(910,sessionStateLocked(),accessFactsLocked(),available,0,generation,token);
                if(plan<=0)return;
                boolean client=(plan&4)!=0;
                if((plan&1)!=0)call=calls=new PhoneWatch(1,client);
                if((plan&2)!=0) {
                    now=music=new PhoneWatch(2,client);
                    nowTitleGen=-1L;
                }
            }
            if(call!=null)call.post(1,0,plan>>>8);
            if(now!=null)now.post(1,0,plan>>>8);
        } catch(Throwable unavailable) { }
    }
    // A new registration replaces the Runnable itself. The old Binder may
    // complete out of order but cannot commit against the replacement.
    private final class PhoneWatch implements Runnable {
        final int channel;
        final long gen=generation;
        final boolean client;
        final int[] receipt={1,0,-1,-1,0};
        java.lang.ref.WeakReference<Object> previous;
        PhoneWatch(int channel,boolean client) { this.channel=channel;this.client=client; }
        int result(int event,int value,Object binder) {
            synchronized(DanpungProjectionOwner.this) {
                boolean current=(channel==1?calls:music)==this;
                int facts=bits(active!=null&&same(active.address,Bridge.sAddr),iap2()==binder,
                        previous!=null&&previous.get()==binder,nowTitleGen==gen,current,generation==gen)
                        |(accessFactsLocked()<<6)|(sessionStateLocked()<<14);
                if(event==0)previous=new java.lang.ref.WeakReference<Object>(binder);
                return (int)WirelessPolicy.evaluate(816,channel,event,facts,receipt,value,0);
            }
        }
        void post(int status,int attempt,int delay) {
            if(delay>0&&(worker==null||!worker.postDelayed(this,delay)))status=6;
            if(logOn())record(channel==1?13:14,nextCallSequence(),status,WirelessPolicy.bounded(gen,0,99999999),
                    attempt,receipt[2],receipt[3]);
        }
        public void run() {
            try {
                Object binder=iap2();
                int attempt=receipt[0],step=result(0,0,binder);
                while(step>0) {
                    int value;
                    switch(step) {
                    case 8: value=subscribe(binder,"Iap2SvcTelephonyStartCallState");break;
                    case 9: value=subscribe(binder,"Iap2SvcTelephonyStartUpdates");break;
                    case 10: value=carPlayFinishedFlag();break;
                    case 11: value=subscribe(binder,"Iap2SvcNowPlayingStart");break;
                    default: post(step&255,attempt,step>>>8);return;
                    }
                    step=result(step,value,binder);
                }
            } catch(Throwable unavailable) { }
        }
    }

    private static volatile Class<?> callHandlerIface;
    private static java.lang.reflect.Method resolveCallMethod(Object handler,String name,Class<?>... params) throws Exception {
        Class<?> api=callHandlerIface;
        if(api==null)try { api=callHandlerIface=Class.forName("com.daudio.app.dipo.e.q"); }
        catch(ClassNotFoundException unavailable) { }
        boolean byInterface=api!=null&&api.isInstance(handler);
        java.lang.reflect.Method method=(byInterface?api:handler.getClass()).getMethod(
                "aM".equals(name)?callDirectionMethod():name,params);
        if(!byInterface)method.setAccessible(true);
        return method;
    }

    private static final class CallEntry {
        final String id, number, name;
        final int status, direction, fields;
        CallEntry(String uuid, String remote, String caller, int state, int dir, int plan) {
            id=uuid; number=remote; name=caller; status=state; direction=dir; fields=plan;
        }
        void apply(Object handler,java.lang.ref.WeakReference<Object> batch) throws Exception {
            if (batch!=callHandlerRef) return;
            resolveCallMethod(handler,"a",String.class,String.class).invoke(handler,number,id);
            if ((fields&2)!=0 && batch==callHandlerRef) resolveCallMethod(handler,"m",String.class).invoke(handler,name);
            if ((fields&4)!=0 && batch==callHandlerRef) resolveCallMethod(handler,"s",Integer.TYPE).invoke(handler,Integer.valueOf(status));
            if ((fields&8)!=0 && batch==callHandlerRef) resolveCallMethod(handler,"aM",Integer.TYPE).invoke(handler,Integer.valueOf(direction));
        }
    }
    private static final Object CALL_STATE_LOCK = new Object();
    private static volatile java.lang.ref.WeakReference<Object> callHandlerRef;
    private static final java.util.LinkedHashMap<String,String> LIVE_CALLS = new java.util.LinkedHashMap<String,String>();
    private static final java.util.ArrayDeque<CallEntry> CALLS = new java.util.ArrayDeque<CallEntry>();
    private static String lastCallUuid;
    private static boolean applyingCall;

    static void resetCallStateCache() {
        synchronized (CALL_STATE_LOCK) {
            callHandlerRef=null; LIVE_CALLS.clear(); lastCallUuid=null;
            CALLS.clear(); applyingCall=false;
        }
    }

    /** The handler has one mutable target. Drain each selection and its fields together, outside the lock. */
    public static void onCpCallStateNoti(Object handler,String remoteId,String callerName,
                                         int status,int direction,String uuid,int presentMask) {
        if (handler==null || presentMask==0) return;
        java.lang.ref.WeakReference<Object> batch;
        synchronized (CALL_STATE_LOCK) {
            if (callHandlerRef==null || callHandlerRef.get()!=handler) {
                resetCallStateCache();
                callHandlerRef=new java.lang.ref.WeakReference<Object>(handler);
            }
            int facts=bits(present(uuid),LIVE_CALLS.containsKey(uuid),LIVE_CALLS.containsKey(lastCallUuid));
            int plan=WirelessPolicy.decide(126,presentMask,status,facts,LIVE_CALLS.size(),CALLS.size(),0);
            if (plan<=0) return;
            batch=callHandlerRef;
            if ((plan&16)!=0) lastCallUuid=uuid;
            String target=lastCallUuid;
            String number=(plan&1)!=0?remoteId:LIVE_CALLS.get(target);
            if (number==null) number="";
            if ((plan&64)!=0) LIVE_CALLS.remove(LIVE_CALLS.keySet().iterator().next());
            if ((plan&32)!=0) LIVE_CALLS.remove(target);
            else LIVE_CALLS.put(target,number);
            CALLS.add(new CallEntry(target,number,(plan&2)!=0 && callerName!=null?callerName:"",
                    status,direction,plan));
            if (applyingCall) return;
            applyingCall=true;
        }
        for (;;) {
            CallEntry next;
            synchronized (CALL_STATE_LOCK) {
                if (batch!=callHandlerRef) return;
                next=CALLS.poll();
                if (next==null) { applyingCall=false; return; }
            }
            try { next.apply(handler,batch); } catch (Throwable ignored) { }
        }
    }

    // A rejected initial subscription and a stalled accepted one have independent budgets.
    long routeRetryGeneration = -1L;

    private boolean routeLiveLocked(long token) {
        return accessLocked(562,token,0,0)==1;
    }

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
            if (o.has(WIRED) || Bridge.sUsb) return null;
            RouteTicket t=o.subscription;
            if (t==null || t.admitLocked(8,null,null,0,unframedLeg?1:0)!=1)
                return NO_ACTIVE_SUBSCRIPTION;
            return o.subscription;
        }
    }

    /** Only stamp fields actually parsed in this maneuver dispatch. */
    public static Object currentManeuverStamp() {
        RouteDispatch md = MANEUVER_DISPATCH.get();
        return md == null ? null : maneuverStamp(md);
    }

    /** Internal correlation for raw leg/angle caches. Public wireless
     * stamps retain the original null convention on USB. */
    public static Object currentManeuverScope() {
        RouteDispatch d=MANEUVER_DISPATCH.get();
        if(d==null)return null;
        Object stamp=maneuverStamp(d);
        return stamp==null?d.wiredToken:stamp;
    }
    private static Object maneuverStamp(RouteDispatch md) {
        if (!dispatchStillLive(md,md.output)) return NO_ACTIVE_SUBSCRIPTION;
        DanpungProjectionOwner o = current;
        if (o == null) return NO_ACTIVE_SUBSCRIPTION;
        synchronized (o) {
            if (current != o) return NO_ACTIVE_SUBSCRIPTION;
            if(o.has(WIRED)||Bridge.sUsb)return md.wiredToken==o.wiredRouteScope&&md.token==null?null:NO_ACTIVE_SUBSCRIPTION;
            RouteTicket t = o.subscription;
            return t != null && md.token == t && t.liveLocked() && !t.ended() ? t : NO_ACTIVE_SUBSCRIPTION;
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
        void approve(RouteTicket receipt,int kind) {
            ticket=receipt;
            laneOnly=kind==3;
            token=laneOnly?LANE_ONLY_TOKEN:kind==1?null:receipt==null?wiredToken:receipt;
            approved=true;
        }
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
        int facts=bits(ticket.liveLocked(),requestedSubscription==ticket,ticket.output==output,
                ticket.queue!=null,ticket.inputThread==Thread.currentThread(),ticket.written!=null);
        return WirelessPolicy.decide(717,7,facts,bits(ticket.ended(),ticket.lost()))==1;
    }

    private boolean recentStopLocked(RouteTicket stopped) {
        int facts=bits(current==this,stoppedTicket!=null && stoppedTicket.get()==stopped,
                subscription==null,requestedSubscription==null,routeLiveLocked(stopped.generation));
        return WirelessPolicy.decide(717,6,facts,0,0,stoppedAt,routeMillis())==1;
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
        if (!has(WIRED) && !Bridge.sUsb) return false;
        if (wiredRouteQueue != queue || wiredRouteOutput != output) {
            cancelWiredClearRetryLocked();
            wiredRouteQueue = queue;
            wiredRouteOutput = output;
            // Long is the OEM-facing type. Object identity, including for
            // small generation numbers, is private to this queue binding.
            wiredRouteScope = new Long(generation);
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
        final Object sender,binder;
        final String[] components;
        final boolean argumentsA,argumentsB;
        Object output,receipt;
        Handler queue;
        Thread inputThread;
        Object written;
        boolean pending;
        long acceptedUptime;
        // An old handler without a 0x5202 envelope cannot date a leg while draining pre-accept input.
        Runnable clearRetry;
        void cancelClearRetryLocked() {
            if (clearRetry != null) {
                queue.removeCallbacks(clearRetry);
                clearRetry = null;
            }
        }
        // Rust owns the per-subscription clock, pulse and retry budget.
        // The only object references are the OEM delivery and handler here.
        final int[] timer = new int[18];
        RouteTicket(DanpungProjectionOwner o,Object source,Object service,String[] names,boolean a,boolean b) {
            owner=o;
            generation=o.generation;
            boolean configured=source!=null&&service!=null&&names!=null&&names.length!=0;
            sender=configured?source:null;
            binder=configured?service:null;
            components=configured?names.clone():null;
            argumentsA=a;
            argumentsB=b;
        }
        boolean refreshable(Object target,long now) {
            return admitLocked(9,null,target,0,bits(lost(),components!=null))==1&&plan(9,0,false,now)==1;
        }
        boolean send() throws Exception {
            return Boolean.TRUE.equals(Class.forName("com.tcc.iap2.IIap2Service")
                    .getMethod("Iap2SvcStartRouteGuidanceUpdate",String[].class,Boolean.TYPE,Boolean.TYPE)
                    .invoke(binder,components.clone(),Boolean.valueOf(argumentsA),Boolean.valueOf(argumentsB)));
        }
        boolean liveLocked() {
            return current==owner && owner.subscription==this && owner.routeLiveLocked(generation);
        }
        int admitLocked(int stage, Handler handler, Object target, long when, int detail) {
            int facts=bits(liveLocked(),ended(),queue!=null,queue==handler,output==target,
                    inputThread==Thread.currentThread(),owner.requestedSubscription==null
                    || owner.requestedSubscription==this,output==null);
            if(stage==8||stage==18||stage==19)
                return (int)WirelessPolicy.evaluate(912,stage,facts,detail,timer,acceptedUptime,when);
            return WirelessPolicy.decide(717,stage,facts,detail,0,acceptedUptime,when);
        }
        boolean ended() { return (timer[0]&1)!=0; }
        boolean lost() { return (timer[0]&4)!=0; }
        long serial(int at) { return ((long)timer[at]<<32)|(timer[at+1]&0xffffffffL); }
        long plan(int event,int arg,boolean alive,long now) {
            int flags=(written!=null?1:0)|(pending?2:0)|(receipt!=null?4:0)
                    |((event==1?alive:owner.lastRecoveryGeneration==generation)?8:0);
            long result=WirelessPolicy.evaluate(52,event,arg,flags,timer,now,owner.lastRecoveryMs);
            return result<0?0:result;
        }
        void apply(long plan) {
            if((plan&2)!=0 && pending) { queue.removeCallbacks(this); pending=false; }
            if((plan&4)!=0)receipt=written;
            if((plan&8)!=0)receipt=null;
            if((plan&16)!=0) {
                owner.lastRecoveryGeneration=generation;
                owner.lastRecoveryMs=serial(6);
            }
            if((plan&256)!=0 && !pending && liveLocked() && queue!=null)
                pending=queue.postDelayed(this,plan>>>16);
        }
        boolean sameProbeLocked() {
            return liveLocked() && receipt==written && plan(5,0,false,0)==1;
        }
        public Boolean call() {
            Object target;
            synchronized(owner) { if(!sameProbeLocked()) return Boolean.FALSE; target=output; }
            if(!routeController(sender,binder,target)) return Boolean.FALSE;
            synchronized(owner) { return Boolean.valueOf(sameProbeLocked() && output==target); }
        }
        private boolean resumeProbe(long writing,int event) {
            synchronized(owner) {
                if(!sameProbeLocked()||serial(12)!=writing)return false;
                long action=plan(event,0,false,event==6?routeMillis():0);
                if(action==0)return false;
                apply(action);
                return true;
            }
        }
        public void run() {
            try {
                Object target,stamp;
                long writing,action;
                synchronized(owner) {
                    pending=false;
                    if(!liveLocked()||Thread.currentThread()!=inputThread)return;
                    action=plan(4,0,false,routeMillis());
                    apply(action);
                    if((action&64)==0)return;
                    target=output;stamp=receipt;writing=serial(12);
                }
                if(!call().booleanValue()||stamp!=routeReceipt(target)
                        ||(stamp==null&&!routeGuidanceAllowed()))return;
                if((action&32)==0) {
                    int sent=(action&16)==0?-1:routeStart(this)?1:0;
                    routeNote(generation,(action&1024)!=0?5:4,sent);
                    if(stamp!=null)resumeProbe(writing,6);
                    return;
                }
                if((action&512)!=0&&turnFlag("tunnelHolding",target,stamp)&&resumeProbe(writing,7))return;
                Object expired=Class.forName("kr.danpung.DanpungCpTurn")
                        .getMethod("expireRoute",Object.class,Object.class,java.util.concurrent.Callable.class)
                        .invoke(null,target,stamp,this);
                if(Boolean.FALSE.equals(expired))resumeProbe(writing,8);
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
            Object expected=ticket.receipt;
            if (!ticket.call().booleanValue() || routeReceipt(ticket.output)!=expected
                    || (expected==null && !routeGuidanceAllowed())
                    || !ticket.call().booleanValue()) return false;
            return ticket.send();
        } catch (Throwable error) { return false; }
    }
    /** Capture the live session/subscription token before buffering a pending 0x5201 route. */
    public static Object routeToken(Object output) {
        DanpungProjectionOwner o=current;
        if(output==null||o==null)return null;
        RouteTicket t;
        synchronized(o) {
            t=o.subscription;
            if(t==null) {
                if(o.accessLocked(571,o.generation,0,0)!=1)return null;
                if(o.wiredRouteOutput!=null&&o.wiredRouteOutput!=output)return null;
                if(o.wiredRouteScope==null) {
                    o.wiredRouteOutput=output;
                    o.wiredRouteScope=new Long(o.generation);
                }
                return o.wiredRouteScope;
            }
        }
        return routeTokenValid(output,t)?t:null;
    }
    public static boolean routeTokenValid(Object output,Object token) {
        if(output==null)return false;
        if(token instanceof RouteTicket) {
            RouteTicket t=(RouteTicket)token;
            synchronized(t.owner) { if(t.admitLocked(0,null,output,0,0)!=1)return false; }
            if(!routeController(t.sender,t.binder,output))return false;
            synchronized(t.owner) { return t.admitLocked(0,null,output,0,0)==1; }
        }
        DanpungProjectionOwner o=current;
        if(o==null||!(token instanceof Long))return false;
        synchronized(o) {
            int facts=bits(o.wiredRouteScope==token,o.wiredRouteOutput==output,
                    o.accessLocked(571,(Long)token,o.subscription==null?0:1,0)==1);
            return routeGate(17,facts,0)==1;
        }
    }
    private static int routeGate(int stage,int facts,int detail) {
        return WirelessPolicy.decide(717,stage,facts,detail);
    }
    public static boolean routeRefresh(Object output) {
        DanpungProjectionOwner o=current;
        if(o==null||output==null)return false;
        try {
            RouteTicket t;
            synchronized(o) {
                t=o.subscription;
                if(t==null||!t.refreshable(output,routeMillis()))return false;
            }
            if(!routeController(t.sender,t.binder,output)||!routeGuidanceAllowed())return false;
            synchronized(o) {
                long now=routeMillis();
                if(!t.refreshable(output,now))return false;
                o.lastRecoveryGeneration=t.generation;
                o.lastRecoveryMs=now;
            }
            boolean accepted=t.send();
            routeNote(t.generation,4,accepted?1:0);
            return accepted;
        } catch(Throwable error) { return false; }
    }
    public static Object routeRequest(Object sender,Object binder,String[] components,boolean a,boolean b) {
        DanpungProjectionOwner o=current;
        if(o==null)return null;
        synchronized(o) {
            if(!o.routeLiveLocked(o.generation))return null;
            routeNote(o.generation,1,-1);
            RouteTicket ticket=new RouteTicket(o,sender,binder,components,a,b);
            if(ticket.sender!=null) {
                o.cancelRouteLocked();
                o.requestedSubscription=ticket;
            }
            return ticket;
        }
    }
    public static void routeStopped(Object sender) {
        DanpungProjectionOwner o=current;
        if(o!=null) synchronized(o) {
            if(o.requestedSubscription!=null && o.requestedSubscription.sender==sender) {
                RouteTicket t = o.subscription;
                int delay=t==null?0:t.admitLocked(10,null,null,0,bits(t==o.requestedSubscription,t.written!=null));
                boolean tail=delay>0;
                Runnable prior = o.revokeDestination;
                if (tail) o.revokeDestination = null;
                o.cancelRouteLocked();
                if (tail) {
                    o.revokeDestination = prior;
                    // The retired ticket is deliberately weak on both sides.
                    // Keep it reachable only for this short late packet window.
                    // Its run() sees a dead subscription and cannot resubscribe.
                    try {
                        if (t.queue.postDelayed(t,delay)) {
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
                int plan=routeGate(14,bits(current==o&&o.generation==t.generation,o.requestedSubscription==t,
                        accepted,t.liveLocked(),t.ended(),t.queue!=null,t.written!=null),0);
                if(plan!=1)return plan==2;
                target=t.output;stamp=t.written;
            }
            if(!routeController(t.sender,t.binder,target) || routeReceipt(target)!=stamp)return false;
            synchronized(o){
                if(!t.liveLocked() || t.ended() || t.output!=target || t.written!=stamp)return false;
                long action=t.plan(3,0,false,routeMillis());
                if(action==0)return false;
                t.apply(action);
                return (action&128)!=0 || t.pending;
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
            return t.admitLocked(5,null,target,0,bits(d.token==null,d.laneOnly,target==null))==1;
        }
    }

    private static RouteDispatch matchingDispatch(ThreadLocal<RouteDispatch> slot,Object output,Object message) {
        RouteDispatch d=slot.get();
        return d!=null&&(output==null||output==d.output)&&(message==null||message==d.message)?d:null;
    }
    public static Object routeMessageToken(Object output,Object message) {
        if(output==null)return null;
        RouteDispatch d=matchingDispatch(ROUTE_DISPATCH,output,message);
        if(d==null)return routeToken(output);
        return dispatchStillLive(d,output)?d.token:Boolean.FALSE;
    }
    public static boolean routeApproved(Object output,Object message) {
        RouteDispatch d=matchingDispatch(ROUTE_DISPATCH,output,message);
        return d==null||dispatchStillLive(d,output);
    }
    public static boolean isLaneOnlyDispatch() {
        RouteDispatch d=ROUTE_DISPATCH.get();
        return d!=null&&d.laneOnly;
    }
    public static boolean isRejectedRouteDispatch(Object output,Object message) {
        RouteDispatch d=matchingDispatch(ROUTE_DISPATCH,output,message);
        return d!=null&&!dispatchStillLive(d,output);
    }
    public static void clearRouteMessageToken(Object output,Object message) {
        if((output!=null||message==null)&&matchingDispatch(ROUTE_DISPATCH,output,message)!=null)
            ROUTE_DISPATCH.remove();
    }
    public static boolean maneuverApproved(Object output,Object message) {
        RouteDispatch d=matchingDispatch(MANEUVER_DISPATCH,output,message);
        return d==null||maneuverStamp(d)!=NO_ACTIVE_SUBSCRIPTION;
    }
    public static void clearManeuverMessageToken(Object output,Object message) {
        if(matchingDispatch(MANEUVER_DISPATCH,output,message)!=null)MANEUVER_DISPATCH.remove();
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
            int facts = ticket != null
                    ? bits(current == owner, owner.subscription == ticket, owner.requestedSubscription == null,
                            owner.requestedSubscription == ticket, ticket.liveLocked(), ticket.ended(),
                            ticket.lost(), ticket.output == output, ticket.queue == queue)
                    : bits(current == owner, owner.subscription == null, owner.has(WIRED), Bridge.sUsb,
                            owner.closing, owner.has(FINALIZED), owner.has(STOPPING), owner.has(POSTED),
                            owner.wiredRouteOutput == output, owner.wiredRouteQueue == queue,
                            owner.wiredRouteScope == wiredScope);
            return WirelessPolicy.decide(657,ticket == null ? 2 : 1,facts,0,0,owner.generation,generation)==1;
        }

        public Boolean call() {
            synchronized (owner) { return Boolean.valueOf(liveLocked()); }
        }

        // The Android queue owns the object identity and detachment.
        boolean dequeueLocked() {
            int slot=WirelessPolicy.decide(684,bits(ticket==null,ticket==null&&owner.wiredClearRetry==this,
                    ticket!=null&&ticket.clearRetry==this));
            if(slot==1)owner.wiredClearRetry=null;
            else if(slot==2)ticket.clearRetry=null;
            else return false;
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
        if(o==null||output==null||dispatch==null)return null;
        int delay=routeGate(15,bits(dispatch.output==output,dispatch.laneOnly,dispatch.token!=null,
                dispatchStillLive(dispatch,output),task instanceof Runnable),0);
        if(delay<=0)return null;
        synchronized (o) {
            ClearRetry guard = new ClearRetry(o, dispatch.ticket, output);
            if (guard.queue == null || !guard.liveLocked()
                    || !guard.queue.postDelayed((Runnable)task,delay)) return null;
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
                .getMethod("dispatchSignal", Object.class, Object.class).invoke(null, output, message)).intValue();
    }

    private static boolean turnFlag(String name,Object output,Object value) {
        try {
            return Boolean.TRUE.equals(Class.forName("kr.danpung.DanpungCpTurn")
                    .getMethod(name,Object.class,Object.class).invoke(null,output,value));
        } catch(Throwable ignored) { return false; }
    }

    public static void maneuverInput(Handler queue,Object output,Object message,android.os.Message event) {
        envelope(queue,output,message,event,true);
    }
    public static void routeInput(Handler queue,Object output,Object message,android.os.Message event) {
        envelope(queue,output,message,event,false);
    }
    private static void envelope(Handler queue,Object output,Object message,android.os.Message event,boolean turn) {
        (turn?ROUTE_DISPATCH:MANEUVER_DISPATCH).remove();
        ThreadLocal<RouteDispatch> slot=turn?MANEUVER_DISPATCH:ROUTE_DISPATCH;
        DanpungProjectionOwner o=current;
        if(o==null||queue==null||output==null||message==null||event==null) { slot.remove();return; }
        RouteDispatch dispatch=new RouteDispatch(output,message);
        slot.set(dispatch);
        try {
            RouteTicket t,stopped;
            long when=event.getWhen();
            synchronized(o) {
                if(current!=o)return;
                if(o.bindWiredRouteLocked(queue,output))dispatch.wiredToken=o.wiredRouteScope;
                t=o.subscription;
                stopped=o.stoppedTicket==null?null:o.stoppedTicket.get();
                if(dispatch.wiredToken==null) {
                    if(turn) {
                        if(t==null||t.admitLocked(1,queue,output,when,0)!=1)return;
                    } else if(t==null) {
                        if(stopped==null||!o.recentStopLocked(stopped)||stopped.admitLocked(4,queue,output,when,0)!=1)return;
                    } else if(t.admitLocked(16,queue,output,when,0)!=1)return;
                }
            }
            if(dispatch.wiredToken!=null) {
                if(!routeTokenValid(output,dispatch.wiredToken))return;
                if(turn) { dispatch.approved=true;return; }
                int kind=routeGate(11,0,routeSignal(output,message));
                synchronized(o) {
                    if(kind<=0||!routeTokenValid(output,dispatch.wiredToken))return;
                    dispatch.approve(null,kind);
                    if(kind==2)o.cancelDestinationLocked();
                }
                if(kind==1)o.markDestinationEnd(dispatch,null);
                return;
            }
            if(t==null) { o.markDestinationEnd(dispatch,stopped);return; }
            if(!routeController(t.sender,t.binder,output)) {
                if(turn)return;
                synchronized(o) {
                    if(!o.retiringLocked(t,output)||t.admitLocked(4,queue,output,when,0)!=1)return;
                }
                o.markDestinationEnd(dispatch,t);
                return;
            }
            synchronized(o) {
                if(turn) {
                    if(t.admitLocked(1,queue,output,when,0)==1)dispatch.approve(t,2);
                    return;
                }
                if(t.admitLocked(18,queue,output,when,0)!=1)return;
            }
            int signal=routeSignal(output,message);
            boolean keep=routeGate(11,0,signal)==2&&turnFlag("routeKeepalive",output,message);
            int proof=(signal<<1)|(routeController(t.sender,t.binder,output)?1:0);
            int kind;
            synchronized(o) {
                kind=t.admitLocked(19,queue,output,when,proof);
                if(kind<=0)return;
                if(kind==3) { dispatch.approve(t,kind);return; }
                long action=t.plan(1,signal,keep,routeMillis());
                if((action&1)==0)return;
                if(kind==2)o.cancelDestinationLocked();
                t.queue=queue;t.inputThread=Thread.currentThread();t.output=output;
                dispatch.approve(t,kind);
                if(t.ended())t.cancelClearRetryLocked();
                t.apply(action);
            }
            if(kind==1)o.markDestinationEnd(dispatch,null);
        } catch(Throwable unavailable) { }
    }
    public static void routeWritten(Object output) {
        try {
            DanpungProjectionOwner o=current; if(o==null) return;
            RouteDispatch d = ROUTE_DISPATCH.get();
            if (d != null && d.output == output && (d.laneOnly || !dispatchStillLive(d, output))) return;
            boolean fromSnapshot = d != null && d.output == output;
            RouteTicket t; long seq;
            synchronized(o) {
                t=o.subscription;
                if(t==null||t.admitLocked(12,null,output,0,bits(fromSnapshot,fromSnapshot&&d.ticket==t))!=1)return;
                seq=t.serial(10);
            }
            Object stamp=routeReceipt(output);
            synchronized(o) {
                if(!t.liveLocked() || t.serial(10)!=seq || stamp==null) return;
                t.written=stamp;
                t.apply(t.plan(2,fromSnapshot?1:0,false,routeMillis()));
            }
        } catch(Throwable ignored) { }
    }

    public static Object routeRequest() {
        return routeRequest(null,null,null,false,false);
    }
    public static boolean routeReply(Object token,boolean accepted,boolean retried) {
        if(!(token instanceof RouteTicket))return false;
        RouteTicket t=(RouteTicket)token;
        DanpungProjectionOwner o=t.owner;
        synchronized(o) {
            int facts=bits(current==o,o.routeLiveLocked(t.generation),t.sender!=null,
                    o.requestedSubscription==t,o.subscription==t,accepted,retried,o.routeRetryGeneration==t.generation);
            int plan=routeGate(13,facts,0);
            if(plan<=0)return false;
            routeNote(t.generation,retried?3:2,accepted?1:0);
            if((plan&2)!=0) { t.acceptedUptime=android.os.SystemClock.uptimeMillis();o.subscription=t; }
            if((plan&4)==0)return false;
            o.routeRetryGeneration=t.generation;
            return true;
        }
    }

    private static void routeNote(long gen, int op, int result) {
        try {
            record(12,WirelessPolicy.bounded(gen,0,99999999),op,result);
        } catch (RuntimeException unavailable) { }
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
            callSequence=WirelessPolicy.nextSequence(callSequence,99999999);
            return (int)callSequence;
        }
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
    static final String DIPO_ACTIVITY="com.daudio.app.dipo.ui.DipoActivity";
    /** Stock DipoService.Z(I)'s flags: NEW_TASK | SINGLE_TOP | CLEAR_TOP. */
    static final int DIPO_ACTIVITY_FLAGS=0x34000000;
    static final int CARPLAY_MODE_PHONE=2;
    /** ABI for the inactive telephony hook. Only the stock DipoService key
     * route below can request a screen, never a parallel HookSwitch event. */
    public static void telephony(CarPlayService cp,Object key,boolean down) { }

    static int[] dipoState(Context context,boolean full) {
        int[] out=new int[] {-1,-1,-1};
        try {
            Object dipo=context.getSystemService("dipo");
            if(dipo==null)return out;
            out[0]=small(DiPOManager.class.getMethod("getCurrentDiPOStat").invoke(dipo));
            if(!full)return out;
            Object mode=DiPOManager.class.getMethod("getCurrentDiPOMode").invoke(dipo);
            if(mode==null)return out;
            Class<?> type=Class.forName("android.dipo.DiPOMode");
            out[1]=small(type.getMethod("getPhoneCall").invoke(mode));
            out[2]=small(type.getMethod("getSpeech").invoke(mode));
        } catch(Throwable error) { }
        return out;
    }
    /** The rest of the stock key-up gate, read from the live DipoService (static field at) by name: {screen, CarPlay
     * call, Bluetooth call (-1 here, btCall fills it later), long press, rear view}; -1 for a value not read. Fields
     * only, never a synchronized DipoService method (fM() and fL() take the service monitor), so the key thread takes no
     * new lock: dY is the mode holder that fM() returns, fI the ModeManager of fL(), fP the PgsManager, hK the
     * long-press flag. CarPlay call is stock co(): call status not 0 or phone call 1. Rear view is isRearViewOn()
     * without isFrontViewOn(), as in stock. */
    static int[] stockKeyGate(Class<?> type,Object service) {
        int[] out=new int[] {-1,-1,-1,-1,-1};
        try {
            Object mode=read(type,"dY",service);
            if(mode!=null) {
                out[0]=small(mode.getClass().getMethod("getScreen").invoke(mode));
                int status=small(mode.getClass().getMethod("getCallStatus").invoke(mode));
                int phone=small(mode.getClass().getMethod("getPhoneCall").invoke(mode));
                out[1]=WirelessPolicy.decide(737,status,phone);
            }
            out[3]=flag(read(type,"hK",service));
            Object modes=read(type,"fI",service);
            if(modes!=null) {
                int rear=flag(modes.getClass().getMethod("isRearViewOn").invoke(modes));
                Object pgs=rear==1?read(type,"fP",service):null;
                int front=pgs==null?-1:flag(pgs.getClass().getMethod("isFrontViewOn").invoke(pgs));
                out[4]=WirelessPolicy.decide(738,rear,front);
            }
        } catch(Throwable error) { }
        return out;
    }
    /** Stock i/f.a: the Bluetooth call helper gi of DipoService reports a call (bf()); 1 yes, 0 no (gi null too, as
     * in stock), -1 unreadable. */
    static int btCall(Object bt) {
        try { return bt==null?0:flag(bt.getClass().getMethod("bf").invoke(bt)); }
        catch(Throwable error) { return -1; }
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
        return WirelessPolicy.bounded(((Integer)value).intValue(),-1,99);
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
    private final int[] idleKey=new int[10];
    private Object idlePressService;

    // Reserve the edge and commit its result under the same owner monitor.
    // The Context does not outlive this owner, and no Binder call runs here.
    private synchronized int keyEdge(Context context,int action,int flags,int tag) {
        int facts=bits(current==this && !closing && context!=null,flags==0,idlePressService==context);
        if(tag==0)idlePressService=null;
        idleKey[0]=(int)finals;
        idleKey[1]=(int)(finals>>>32);
        int result=(int)WirelessPolicy.evaluate(734,action,facts,tag,idleKey,monoNs(),generation);
        if(tag>0&&result==1)idlePressService=context;
        return result;
    }

    public static boolean openIdlePhone(Context context,int action,int flags) {
        try {
            DanpungProjectionOwner owner=current;
            if(owner==null)return false;
            int tag=owner.keyEdge(context,action,flags,0);
            if(tag<=0)return false;
            Class<?> type=Class.forName(DIPO_SERVICE);
            Object service=read(type,"at",null);
            Object bt=service==null?null:read(type,"gi",service);
            Object headset=bt==null?null:read(bt.getClass(),"dw",bt);
            // bf() can synchronously change the mode or replace the headset.
            if(headset==null||btCall(bt)!=0)return false;
            int[] mode=dipoState(context,true);
            int[] gate=stockKeyGate(type,service);
            return WirelessPolicy.decide(735,mode[0],mode[1],mode[2],flag(read(type,"gD",service)))==1
                    && WirelessPolicy.decide(736,gate[0],gate[1],gate[3],gate[4],action,0)==1
                    && service==read(type,"at",null) && bt==read(type,"gi",service)
                    && headset==read(bt.getClass(),"dw",bt)
                    && owner.keyEdge(context,action,flags,tag)==2 && openPhone(context);
        } catch(Throwable ignored) { return false; }
    }

    /** Passive stock call-key trace. Do not invoke bf() on paths where stock skips it. */
    public static void callKeyStock(Object service,int action,int flags) {
        if(service==null||!logOn())return;
        try {
            Class<?> type=Class.forName(DIPO_SERVICE);
            if(service!=read(type,"at",null))return;
            int wl=Bridge.sCpWireless||Bridge.sCpClient?1:0;
            int stat=service instanceof Context?dipoState((Context)service,false)[0]:-1;
            int[] gate=stockKeyGate(type,service);
            int tmu=flag(read(type,"gD",service));
            if(WirelessPolicy.decide(741,action,flags,gate[0],gate[3]|gate[1])==1)
                gate[2]=btCall(read(type,"gi",service));
            int[] row={nextCallSequence(),0,0,0,wl,stat,gate[0],gate[1],gate[2],gate[3],gate[4],0,0};
            if(WirelessPolicy.evaluate(61,action,flags,tmu,row,0,0)==0)record(16,row);
        } catch(Throwable error) { }
    }
    public static boolean allowAuto(String address) {
        DanpungProjectionOwner owner=current;
        return owner==null||owner.authorizeSpp(address,null,0,false);
    }
    private static boolean isPeer(Peer p,String address,int user) {
        return p!=null&&p.user==user&&same(address,p.address);
    }
    boolean autoAllowedLocked(String address,int user) {
        return WirelessPolicy.decide(481,bits(current==this,closing,deleted.containsKey(address),
                blocked.containsKey(user+":"+address),explicitConnect!=null,isPeer(explicitConnect,address,user),
                active!=null,isPeer(active,address,user)),user,sessionStateLocked())==1;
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
    boolean postDelayedFor(long token,int operation,Peer peer,long delay) {
        if(worker==null||!worker.postDelayed(new Work(this,token,operation,peer,0),delay)) { log("worker rejected delayed operation");return false; }
        return true;
    }
    static final class Work implements Runnable {
        final DanpungProjectionOwner owner;final long generation,binding;final int operation;final Peer peer;final int why;
        final int[] receipt;
        Work(DanpungProjectionOwner owner,long generation,int operation,Peer peer,int why) {
            this(owner,generation,operation,peer,why,operation==OP_RECHECK_FINALIZE?owner.ending:owner.stopReceipt);
        }
        Work(DanpungProjectionOwner owner,long generation,int operation,Peer peer,int why,int[] ticket) {
            this.owner=owner;this.generation=generation;this.operation=operation;this.peer=peer;this.why=why;
            receipt=ticket;binding=owner.managerBindGen;
        }
        public void run() { owner.run(generation,operation,peer,why,binding,receipt); }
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
        return peer!=null && WirelessPolicy.decide(483,bits(same(address,peer.address),
                present(serial)&&!"null".equals(serial),present(peer.deviceId),same(serial,peer.deviceId)),
                user,peer.user)==1;
    }
    @Override public void disconnectPP(int type,String address,String serial,int transfer) {
        cancelConnectionPP(type,address,serial,transfer);
    }
    @Override public void cancelConnectionPP(int type,String address,String serial,int transfer) {
        int route=WirelessPolicy.decide(833,type,transfer,(present(address)||present(serial))?1:0);
        if(route==2) {
            synchronized(this) { if(!wiredStopLocked())return; }
            postStop(16,null,WHY_WIRED_SWITCH);
            return;
        }
        if(route!=1)return;
        int id=-1;
        try { id=user(); } catch(Exception ignored) { }
        Peer stop;
        synchronized(this) {
            Peer p=pendingAttempt==null?null:pendingAttempt.peer;
            Peer d=deferredAttempt==null?null:deferredAttempt.peer;
            int matches=bits(slotMatches(p,address,serial,id),slotMatches(connectRequest,address,serial,id),
                    slotMatches(d,address,serial,id),slotMatches(active,address,serial,id),
                    slotMatches(explicitConnect,address,serial,id),active!=null&&active.generation==generation,
                    explicitConnect!=null&&explicitConnect.generation==generation);
            int plan=WirelessPolicy.decide(832,matches,sessionStateLocked());
            if(plan<=0)return;
            if((plan&3)!=0) {
                blocked.put(((plan&1)!=0?p:connectRequest).key(),Boolean.TRUE);
                if((plan&1)!=0)pendingAttempt=null;
                connectRequest=null;
            }
            if((plan&4)!=0) { blocked.put(d.key(),Boolean.TRUE);deferredAttempt=null; }
            stop=(plan&8)!=0?active:(plan&16)!=0?explicitConnect:null;
            if(stop!=null)blocked.put(stop.key(),Boolean.TRUE);
        }
        if(stop!=null)postFor(stop.generation,3,stop,WHY_REQUESTED);
    }
    @Override public void connectPP(int type,String address,String serial,int transfer) {
        String target=normal(address);
        if(WirelessPolicy.decide(833,type,transfer)!=1||!BluetoothAdapter.checkBluetoothAddress(target))return;
        try {
            int user=user();
            Peer peer;Attempt attempt;long tok;
            synchronized(this) {
                Peer prior=known.get(user+":"+target);
                int facts=bits(closing,prior!=null,present(serial)&&!"null".equals(serial),
                        prior!=null&&same(serial,prior.deviceId));
                int plan=WirelessPolicy.decide(834,facts,user);
                if(plan<=0)return;
                peer=plan==1?new Peer(target,serial==null?"":serial,"","",user,generation,false)
                        :new Peer(prior.address,prior.deviceId,prior.mac,prior.name,prior.user,generation);
                Attempt prev=pendingAttempt;
                attempt=new Attempt(peer);
                if(prev!=null&&WirelessPolicy.decide(656,4,bits(prev.early!=null,prev.peer.user==user,
                        same(prev.peer.address,peer.address)))==1) {
                    attempt.early=prev.early;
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
        void clearLocked() {
            boundBinder=null;manager=null;deathRecipient=null;inFlightThread=null;
            bindState=BIND_NONE;
            notifyAll();
        }
        void onBinderDied(IBinder deadBinder,long gen) {
            synchronized(this) {
                if(boundBinder!=deadBinder||bindGen!=gen)return;
                clearLocked();
            }
            DanpungProjectionOwner value=current;
            if(value!=null)value.onPpBinderChanged();
        }
        synchronized boolean finish(IBinder raw,long stamp,boolean added,boolean live) {
            int result=WirelessPolicy.decide(631,raw==boundBinder?1:0,bindState,added?1:0,live?1:0,stamp,bindGen);
            if(result<0)return false;
            if(result==BIND_NONE) { clearLocked();return false; }
            bindState=result;
            inFlightThread=null;
            notifyAll();
            return result==BIND_CONFIRMED;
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
        int plan;
        synchronized(this) {
            plan=WirelessPolicy.decide(831,sessionStateLocked(),bits(active!=null,has(STOPPING),has(POSTED)));
            if(plan>0)phase(UNBOUND,0,0,0);
        }
        if(plan==3)post(0,null);
    }
    boolean register() throws Exception {
        if(!alive())return false;
        long waits=0L;
        IPPManager mgr=null;
        long confirmedGen=-1L;
        boolean newlyBound=false;
        while(true) {
            IBinder raw=ServiceManager.getService("phoneprojection");
            if(!binderAlive(raw)) {
                synchronized(actions) {
                    if(raw!=null&&actions.boundBinder==raw)actions.clearLocked();
                    if(actions.boundBinder==null) { manager=null;managerBindGen=-1L; }
                }
                return false;
            }
            long observed;
            boolean different;
            synchronized(actions) {
                observed=actions.bindGen;
                different=actions.boundBinder!=raw;
            }
            // Service lookup and proxy construction may call back into the application.
            IPPManager candidate=different?IPPManager.Stub.asInterface(raw):null;
            IBinder latest=different?ServiceManager.getService("phoneprojection"):raw;
            IBinder oldBinder=null;
            BinderDeath oldDeath=null,newDeath=null;
            synchronized(actions) {
                int facts=bits(actions.manager!=null,actions.boundBinder==raw,
                        actions.inFlightThread==Thread.currentThread(),actions.boundBinder!=null,
                        observed==actions.bindGen,latest==raw,different,candidate!=null);
                int plan=WirelessPolicy.decide(830,facts,actions.bindState,0,0,waits,0);
                if(plan<=0)return false;
                if(plan>=3) {
                    waits+=1L;
                    if(plan>3)try { actions.wait(plan); }
                    catch(InterruptedException stopped) { Thread.currentThread().interrupt();return false; }
                    continue;
                }
                if(plan==2) {
                    mgr=actions.manager;confirmedGen=actions.bindGen;
                } else {
                    mgr=candidate;
                    if(mgr==null)return false;
                    oldBinder=actions.boundBinder;oldDeath=actions.deathRecipient;
                    confirmedGen=++actions.bindGen;
                    newDeath=new BinderDeath(raw,confirmedGen);
                    actions.boundBinder=raw;actions.manager=mgr;actions.deathRecipient=newDeath;
                    actions.bindState=BIND_IN_FLIGHT;
                    actions.inFlightThread=Thread.currentThread();
                }
            }
            if(newDeath!=null) {
                if(oldBinder!=null&&oldBinder!=raw&&oldDeath!=null)unlinkDeath(oldBinder,oldDeath);
                if(!linkDeath(raw,newDeath)) {
                    actions.finish(raw,confirmedGen,false,false);
                    return false;
                }
                try { mgr.addPPActionListener(actions); }
                catch(Exception error) {
                    actions.finish(raw,confirmedGen,false,binderAlive(raw));
                    throw error;
                }
                actions.finish(raw,confirmedGen,true,true);
            }
            // A callback can install a different binder without killing the old one.
            IBinder currentService=ServiceManager.getService("phoneprojection");
            synchronized(actions) {
                if(WirelessPolicy.decide(635,actions.manager==mgr&&currentService==raw?1:0,
                        actions.bindState,0,0,confirmedGen,actions.bindGen)==1) {
                    if(confirmedGen>=managerBindGen) {
                        manager=mgr;managerBindGen=confirmedGen;
                    }
                    newlyBound=newDeath!=null;
                    break;
                }
            }
            if(WirelessPolicy.decide(634,0,0,0,0,waits,0)!=1)return false;
            waits+=1L;
        }
        boolean add;
        synchronized(this) {
            int result=phase(18,bits(current==this,manager!=null,closing,
                    newlyBound,receiverRegistered,registeringReceiver),0,confirmedGen);
            if(result<=0)return false;
            add=result==2;
            if(add)registeringReceiver=true;
        }
        if(add) {
            boolean attached=false;
            try {
                service.registerReceiver(bonds,new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED));
                attached=true;
            } finally {
                synchronized(this) {
                    registeringReceiver=false;
                    receiverRegistered=attached;
                }
            }
            // Both the original close and its Handler cleanup can run
            // synchronously while Android is registering this receiver.
            if(!alive())unregister();
        }
        return alive();
    }
    WLDeviceInfo info(Peer peer) {
        return new WLDeviceInfo(peer.address,peer.name,peer.mac,peer.deviceId,peer.user,1,1,false,true,true);
    }
    boolean matches(WLDeviceInfo info,Peer peer) {
        if(info==null||peer==null)return false;
        String serial=info.getWLDevSerialNum();
        return WirelessPolicy.decide(484,bits(same(info.getWLDevBtAddr(),peer.address),
                info.getWLDevUserType()==peer.user,present(serial)&&!"null".equals(serial),same(serial,peer.deviceId),
                peer.learned,present(peer.deviceId)&&!"null".equals(peer.deviceId)),
                info.getWLDType(),info.getWLTransferType())==1;
    }
    boolean connected(long token,Peer peer) {
        synchronized(this) {
            return WirelessPolicy.decide(491,bits(validLocked(token),active==peer,has(STOPPING),
                    blocked.containsKey(peer.key()),deleted.containsKey(peer.address)),sessionStateLocked())==1;
        }
    }
    private void quiet(long token,int reason) {
        synchronized(quietLine) {
            int n=(int)WirelessPolicy.evaluate(913,reason,0,0,quietLine,token,0);
            if(n>0&&n<=24&&logOn())Log.i(TAG,new String(quietLine,3,n));
        }
    }
    static String queryCpConnectedAddress(IPPManager mgr) {
        if(mgr==null)return null;
        try {
            Object value=mgr.getClass().getMethod("getCPConnectedBTAddress").invoke(mgr);
            if(value==null)return "";
            return normal(String.valueOf(value));
        } catch(Throwable ignored) { return null; }
    }
    private boolean samePp(IPPManager target,long bind) {
        IBinder live=ServiceManager.getService("phoneprojection");
        boolean usable=binderAlive(live);
        synchronized(actions) {
            return WirelessPolicy.decide(632,bits(usable,live==actions.boundBinder,target==actions.manager,
                    target==manager,actions.bindState==BIND_CONFIRMED),actions.bindState,0,0,bind,actions.bindGen)==1;
        }
    }
    private boolean mayPublish(long token,Peer peer,IPPManager target,long bind) {
        boolean activeNow=activated();
        boolean bonded=paired(peer.address);
        boolean bound=samePp(target,bind);
        int profileNow=user();
        synchronized(this) {
            return WirelessPolicy.decide(633,bits(profileNow==peer.user,activeNow,bonded,bound,
                    connected(token,peer),Bridge.sUsb),sessionStateLocked(),0,0,bind,managerBindGen)==1;
        }
    }

    private boolean sameEndService(IPPManager target,long bind,long issued) {
        boolean bound=samePp(target,bind);
        return WirelessPolicy.decide(653,bits(bound,manager==target,managerBindGen==bind),0,0,0,bind,issued)==1;
    }
    private boolean acceptEnd(long token,Peer peer,IPPManager target,long bind) {
        boolean bound=samePp(target,bind);
        synchronized(this) {
            int facts=bits(validLocked(token),active==peer,endSubmitting==peer,
                    manager==target,bound,closing);
            if(phase(ACCEPTED_END,facts,0,bind)!=1)return false;
            currentRetry=null;explicitConnect=null;activeAttempt=null;
            return true;
        }
    }
    void publish(long token,boolean refresh) throws Exception {
        IPPManager target;
        Peer peer;boolean end;
        long curBindGen;
        int plan;
        synchronized(this) {
            target=manager;curBindGen=managerBindGen;
            peer=active;end=has(FINALIZED);
            int facts=bits(validLocked(token),aaSuppressedGen==token,peer!=null,
                    peer!=null&&blocked.containsKey(peer.key()),peer!=null&&deleted.containsKey(peer.address));
            plan=phase(PUBLISH,refresh?1:0,facts,curBindGen);
        }
        if(plan==0)return;
        if(plan>=256){quiet(token,plan>>>8);return;}
        if(end) {
            publishEnd(token,peer,target,curBindGen,plan);
            return;
        }
        boolean live=connected(token,peer);
        boolean sameUser=live && user()==peer.user;
        boolean bonded=sameUser && paired(peer.address);
        int denied=WirelessPolicy.decide(686,live?1:0,sameUser?1:0,bonded?1:0,bonded&&activated()?1:0);
        if(denied!=0) { quiet(token,denied);return; }
        if(!samePp(target,curBindGen))return;
        WLDeviceInfo record=target.getWLDeviceInfo(peer.address,peer.deviceId,peer.user);
        if(!connected(token,peer)) { quiet(token,14);return; }
        if(record==null) {
            int recordPlan;
            synchronized(this) {
                recordPlan=WirelessPolicy.decide(474,bits(validLocked(token)&&active==peer,deleted.containsKey(peer.address),
                        known.containsKey(peer.key()),status3Confirmed(),blocked.containsKey(peer.key())));
                if(recordPlan==1)known.remove(peer.key());
                if(recordPlan==16||recordPlan==17)blocked.put(peer.key(),Boolean.TRUE);
            }
            if(recordPlan<0||recordPlan>1) { quiet(token,recordPlan);return; }
            if(recordPlan==1)log("r4 CP record deleted between sessions; registering again like stock");
            if(!mayPublish(token,peer,target,curBindGen)) { quiet(token,18);return; }
            target.requestWLDeviceInfoAdd(info(peer));
            if(!connected(token,peer)) { quiet(token,19);return; }
            record=target.getWLDeviceInfo(peer.address,peer.deviceId,peer.user);
        }
        // No update overwrites a pre-existing record or its preferences.
        boolean matched=record!=null&&matches(record,peer);
        live=matched && connected(token,peer);
        denied=WirelessPolicy.decide(687,record!=null?1:0,matched?1:0,live?1:0,live&&user()==peer.user?1:0);
        if(denied!=0) { quiet(token,denied);return; }
        boolean confirmed=(plan&16)!=0&&same(queryCpConnectedAddress(target),peer.address);
        if(confirmed||(plan&32)!=0) {
            if(!mayPublish(token,peer,target,curBindGen)) { quiet(token,11);return; }
            if(!confirmed) {
                target.requestWLDeviceReadyStatusUpdate(record,1);
                synchronized(this) {
                    if(phase(READY,bits(validLocked(token),active==peer),0,curBindGen)!=1)return;
                }
            }
        }
        if(!confirmed) {
            if(!mayPublish(token,peer,target,curBindGen)) { quiet(token,23);return; }
            synchronized(this) {
                if(phase(ATTEMPT,bits(connected(token,peer),active==peer),0,curBindGen)!=1)return;
            }
            try { target.requestWLDeviceConnectStatusUpdate(record,3); }
            catch(Exception lost) {
                boolean seen=same(peer.address,queryCpConnectedAddress(target));
                boolean bound=seen&&samePp(target,curBindGen)&&user()==peer.user;
                synchronized(this) {
                    phase(22,bits(validLocked(token),active==peer,bound),0,curBindGen);
                }
                throw lost;
            }
            if(!mayPublish(token,peer,target,curBindGen))return;
        }
        if(!confirmStart(token,peer,curBindGen))return;
        log(confirmed?"wireless connected confirmed from remote state":"wireless connected submitted from native session");
        armPhoneServices(token);
    }
    private synchronized boolean confirmStart(long token,Peer peer,long bind) {
        if(phase(CONFIRM,bits(connected(token,peer),active==peer),0,bind)!=1)return false;
        resetEndLocked(1);
        known.put(peer.key(),peer);explicitConnect=null;activeAttempt=null;deferredAttempt=null;
        dropSamePeerOwedEndsLocked(peer);consumeFreshBondLocked(peer);
        return true;
    }
    private void publishEnd(long token,Peer peer,IPPManager target,long bind,int plan) throws Exception {
        long tries,issued;
        synchronized(this) { tries=currentEndTries();issued=confirmedBindGen(); }
        if(!sameEndService(target,bind,issued)||user()!=peer.user||activated())return;
        String remote=plan==2||tries>0L?queryCpConnectedAddress(target):null;
        boolean bound=sameEndService(target,bind,issued);
        boolean projected=activated();
        int profileId=user();
        int action;
        synchronized(this) {
            action=phase(17,bits(validLocked(token),active==peer,endSubmitting==peer,
                    manager==target,bound,projected,profileId==peer.user),
                    bits(remote!=null,same(peer.address,remote),"".equals(remote)),tries);
            if(action<=0)return;
            endSubmitting=peer;
        }
        try {
            if(action==1)target.requestWLDeviceConnectStatusUpdate(info(peer),4);
            if(acceptEnd(token,peer,target,bind))
                log(action==1?"wireless end submitted after inactive barrier":"wireless end confirmed cleared on remote");
        } catch(Exception error) {
            int retry;
            synchronized(this) {
                if(endSubmitting==peer)endSubmitting=null;
                retry=phase(FAILED_END,bits(validLocked(token),active==peer,
                        hasOwedEndForLocked(peer)),0,tries);
                if(retry==2)enqueueOwedEndLocked(new OwedEnd(peer,plan,tries+1L,bind));
            }
            if(retry!=0)scheduleEndRetry(retry==1?peer:null);
            log("wireless end unavailable");
        } finally { synchronized(this) { if(endSubmitting==peer)endSubmitting=null; } }
    }
    synchronized boolean hasOwedEnds() { return owedEnds.size()>0; }
    private void scheduleEndRetry(Peer peer) {
        int[] ticket=new int[0];
        boolean live=peer!=null;
        int delay;long token;
        synchronized(this) {
            delay=phase(15,bits(closing,live||!owedEnds.isEmpty(),(live?currentRetry:owedRetry)!=null,
                    live,live&&active==peer),0,0);
            if(delay<=0)return;
            if(live)currentRetry=ticket;else owedRetry=ticket;
            token=generation;
        }
        boolean posted=false;
        try {
            posted=worker!=null&&worker.postDelayed(new Work(this,token,OP_END_RETRY,peer,0,ticket),delay);
        } finally {
            if(!posted)synchronized(this) {
                phase(16,currentRetry==ticket?1:0,0,0);
                if(currentRetry==ticket)currentRetry=null;
                if(owedRetry==ticket)owedRetry=null;
            }
        }
    }
    // The peer and binder remain in DiPO. Rust reserves each owed end
    // across the query and actual send. Only the current receipt may retry.
    private synchronized int retired(OwedEnd oe,int event,boolean due,int proof) {
        int flags=bits(closing,owedEnds.contains(oe),status3Attempted()&&active!=null
                &&active.generation!=oe.peer.generation,active!=null,status3Confirmed(),has(FINALIZED),
                isPeer(active,oe.peer.address,oe.peer.user),due,owedRetry!=null);
        int plan=(int)WirelessPolicy.evaluate(922,event,flags,proof,oe.state,0,0);
        if(plan==1||plan==5)owedEnds.remove(oe);
        return plan;
    }
    void drainOwedEnds(boolean retryDue) {
        OwedEnd[] snapshot;
        synchronized(this) {
            if(closing||owedEnds.isEmpty())return;
            snapshot=owedEnds.toArray(new OwedEnd[owedEnds.size()]);
        }
        boolean schedule=false;
        for(OwedEnd oe:snapshot) {
            int plan=retired(oe,0,retryDue,0);
            if(plan!=2&&plan!=3)continue;
            IPPManager target=manager;
            long bind=managerBindGen;
            try {
                boolean bound=user()==oe.peer.user&&sameEndService(target,bind,oe.binding);
                String remote=bound&&plan==2?queryCpConnectedAddress(target):null;
                bound=bound&&sameEndService(target,bind,oe.binding);
                boolean profileOk=bound&&user()==oe.peer.user;
                synchronized(this) {
                    int proof=bits(profileOk,bound&&manager==target&&managerBindGen==bind,
                            "".equals(remote),remote==null,same(oe.peer.address,remote));
                    if(retired(oe,1,retryDue,proof)!=3)continue;
                }
                target.requestWLDeviceConnectStatusUpdate(info(oe.peer),4);
            } catch(Exception error) {
                int retry=retired(oe,2,retryDue,0);
                if(retry==4)schedule=true;
                else if(retry==5)log("r4 owed end exhausted retries; unconfirmed");
                continue;
            }
            retired(oe,3,retryDue,0);
            log("r4 previous wireless end submitted after generation change");
        }
        if(schedule)scheduleEndRetry(null);
    }
    void reconcileOwedEnds(long token,int[] ticket) throws Exception {
        boolean retryCurrent=false;
        synchronized(this) {
            if(closing||ticket==null)return;
            if(ticket==currentRetry) {
                currentRetry=null;
                if(!validLocked(token))return;
                retryCurrent=phase(END_RETRY,active!=null?1:0,0,0)==1;
            } else if(ticket==owedRetry)owedRetry=null;
            else return;
        }
        // A notification addressed to a dead binding is never transferable.
        if(!register())return;
        if(retryCurrent)publish(token,false);
        else drainOwedEnds(true);
    }
    // Platform calls can enter the listener. Check the request again after the last read.
    private boolean selectionAllowed(int stage,long token,Peer peer,Attempt request,
                                     IPPManager pp,long bind,Object bt) {
        boolean live=activated();
        boolean bonded=paired(peer.address);
        boolean bound=samePp(pp,bind);
        int profileNow=user();
        synchronized(this) {
            boolean holds=request!=null ? pendingAttempt==request&&connectRequest==peer
                    : explicitConnect==peer&&activeAttempt!=null&&activeAttempt.peer==peer&&activeAttempt.binding==bind;
            return phase(SELECTION+stage,bits(validLocked(token),holds,profileNow==peer.user,
                    bonded,bound,bt==Bridge.sBtcm,bt!=null,live,Bridge.sUsb,deleted.containsKey(peer.address)),
                    bits(pendingAttempt!=null,blocked.containsKey(peer.key())),bind)==1;
        }
    }
    private boolean approvedNow(long token,Peer peer,Object bt) {
        long bind;
        synchronized(this) {
            if(peer==null||activeAttempt==null||activeAttempt.peer!=peer||!validLocked(token))return false;
            bind=activeAttempt.binding;
        }
        return selectionAllowed(2,token,peer,null,manager,bind,bt);
    }
    private void waitDetached(long token,Peer peer) {
        synchronized(this) {
            if(!validLocked(token)||activeAttempt==null||activeAttempt.peer!=peer||has(SEEN))return;
            activeAttempt.detachTicket=queueToken;
            activeAttempt.detachAddress=Bridge.sAddr;
        }
        sendDetach();
        if(!postDelayedFor(token,8,peer,stopDelay(8,0)))releaseFallback(peer);
    }
    private static boolean replaySpp(CarPlayReturn result,int proof) {
        return WirelessPolicy.decide(495,bits(result==CarPlayReturn.OK,proof==3,proof>0,
                Bridge.sSession,Bridge.sUsb,Bridge.sCpClient,Bridge.sCpWireless))==1;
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
            sameLive=active!=null && WirelessPolicy.decide(494,
                    bits(validLocked(token),has(STOPPING),slotMatches(active,peer.address,peer.deviceId,peer.user)),
                    sessionStateLocked())==1;
            needReconcile=WirelessPolicy.decide(688,status3Confirmed()?1:0,0,0,0,confirmedBindGen(),curBindGen)==1;
        }
        if(sameLive) {
            revokePendingAttempt(attempt);
            if(needReconcile&&activated())publish(token,false);
            else log("connect silent 2");
            return;
        }
        if(activated()) { log("connect silent 2");return; }
        IPPManager pp=manager;
        WLDeviceInfo record=pp.getWLDeviceInfo(peer.address,peer.deviceId,peer.user);
        if(!matches(record,peer)||!record.getWLDOnOff()) { log("connect silent 4");return; }
        if(!valid(token))return;
        String mac=record.getWLDevMacAddr(),name=record.getWLDevName();
        Object before;
        synchronized(this) { before=attempt.sppLoss; }
        com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager bt=Bridge.sBtcm;
        boolean sppConnected=bt!=null&&bt.IbtcmIsSppConnectedDevice(peer.address);
        if(!selectionAllowed(0,token,peer,attempt,pp,curBindGen,bt))return;
        long next;
        boolean carried,dropped;
        int choice;
        Peer target;
        synchronized(this) {
            if(!validLocked(token)||pendingAttempt!=attempt||connectRequest!=peer||deleted.containsKey(peer.address))return;
            long nowNs=monoNs();
            int evidence=attempt.proof(before,bt,sppConnected,nowNs);
            Peer deferred=deferredAttempt==null?null:deferredAttempt.peer;
            choice=WirelessPolicy.decide(492,bits(status3Confirmed(),explicitConnect!=null&&explicitConnect.user!=peer.user,
                    active!=null&&active.user!=peer.user,sessionOriginUser()>=0&&sessionOriginUser()!=peer.user,Bridge.sUsb),
                    sessionStateLocked(),bits(peer.learned,bt!=null,Bridge.sSession,same(Bridge.sAddr,peer.address),
                            freshBondAddr!=null&&!same(freshBondAddr,peer.address),deferred!=null&&deferred.user!=peer.user,
                            isPeer(deferred,peer.address,peer.user)),evidence);
            if(choice<0)return;
            pendingAttempt=null;connectRequest=null;
            if(choice==1) {
                Peer later=new Peer(peer.address,peer.deviceId,mac,name,peer.user,generation,peer.learned);
                deferredAttempt=new Attempt(later);
                return;
            }
            carried=carryEndLocked();
            if(shouldRetirePreviousLocked(nowNs))pushRetiringLocked(new SessionSlot(this,nowNs));
            cancelScreenLocked();
            beginEpochLocked(SELECTED,0L,peer.user,false);
            selectedAutoGeneration=next=generation;
            target=new Peer(peer.address,peer.deviceId,mac,name,peer.user,next,peer.learned);
            explicitConnect=target;
            activeAttempt=new Attempt(target);
            activeAttempt.binding=curBindGen;
            activeAttempt.sppLoss=attempt.sppLoss;
            if(evidence==3)activeAttempt.early=attempt.early;
            if((choice&2)!=0)deferredAttempt=null;
            if((choice&4)!=0)clearFreshBondLocked();
            if((choice&8)!=0)Bridge.sAddr=peer.address;
            handshake=null;pendingHandshake=peer.learned?peer.address:null;blocked.remove(peer.key());
            aaSuppressedGen=-1L;if(same(lastBlockedPeer,peer.address))lastBlockedPeer=null;
            queueToken=new int[0];cancelTarget=null;blockedEnded=null;held=null;
            dropped=fallback!=null;fallback=null;
        }
        stopDropped();
        if((choice&8)!=0)log("r4 bridge address follows explicit learned peer");
        if((choice&32)!=0)log("r4 bridge address kept: another phone's BT attach is live");
        if((choice&16)!=0)log("r4 newer explicit connect supersedes one with no native session");
        if(carried)log("r4 previous session end carried across explicit connect");
        if(dropped)log("cp fallback cancelled");
        if(!valid(next))return;
        if(!selectionAllowed(1,next,target,null,pp,curBindGen,bt)) {
            synchronized(this) {
                if(validLocked(next)&&explicitConnect==target) {
                    explicitConnect=null;activeAttempt=null;pendingHandshake=null;phase(ABANDON,0,0,0);
                }
            }
            log("connect silent 6");return;
        }
        int start,proof;
        synchronized(this) {
            if(!validLocked(next)||explicitConnect!=target||activeAttempt==null||activeAttempt.peer!=target)return;
            proof=activeAttempt.proof(before,bt,sppConnected,monoNs());
            int launch=phase(LAUNCH,bits(Bridge.sCpClient,Bridge.sCpWireless,btAttachPending),
                    bits(peer.learned,Bridge.sSession,same(Bridge.sAddr,peer.address),proof>0),monoNs());
            if(launch<=0)return;
            start=launch&7;
            if((launch&8)!=0)activeAttempt.early=null;
        }
        // Wrapper may return Bonjour's success after native connect fails.
        // Only real started+live events publish connection success.
        CarPlayReturn result=CarPlayReturn.OK;
        try {
            if(start==1) {
                result=service.connectCarPlay(peer.deviceId);
                if(replaySpp(result,proof)) {
                    if(!selectionAllowed(1,next,target,null,pp,curBindGen,bt)) { releaseFallback(target);return; }
                    boolean replay;
                    synchronized(this) {
                        if(!validLocked(next)||activeAttempt==null||activeAttempt.peer!=target)return;
                        int verified=activeAttempt.proof(before,bt,sppConnected,monoNs());
                        replay=replaySpp(result,verified);
                        activeAttempt.early=null;
                    }
                    if(replay)Bridge.onSppUp(peer.address);
                }
            }
            else if(start==2) {
                waitDetached(next,target);
                log("r4 explicit peer supersedes another phone's BT attach; detach sent");
            }
            else if(start==3)Bridge.onSppUp(peer.address);
            else if(start==4)Bridge.scheduleSppConnect(peer.address);
            else { releaseFallback(target);return; }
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
        if(start!=2&&watched!=null&&watched.generation==next)
            watchSelection(next,watched,peer.learned);
        log(peer.learned?"explicit wireless native connect requested":"explicit paired-peer bootstrap requested");
    }
     
    void expire(long token,Peer peer) throws Exception {
        if(peer==null)return;
        int plan;
        synchronized(this) {
            int facts=bits(explicitConnect==peer,has(SEEN),closing,peer.learned,fallback!=null,fallback==peer);
            plan=(int)WirelessPolicy.evaluate(66,19,facts,0,link,generation,peer.generation);
            if(plan<=0)return;
            if(plan!=1) {
                explicitConnect=null;activeAttempt=null;
                if(plan==3)fallback=null;
            }
        }
        if(plan==1) { bootstrapOnce(token,peer);return; }
        log("r4 explicit connect produced no native session; explicit lock released");
        try { kr.danpung.cpc.DanpungTheme.noteWirelessBootstrap(); } catch(Throwable error) { log("theme unavailable"); }
        if(plan==3)log("cp fallback no session");
    }
    void cancelExpire(long token,Peer peer) {
        synchronized(this) {
            if(peer!=null&&cancelTarget==peer&&!has(SEEN)&&generation==token)cancelTarget=null;
            if(peer!=null&&blockedEnded==peer)blockedEnded=null;
        }
    }
     
    boolean bootstrapPeer(long token,Peer peer) throws Exception {
        Attempt probing;Object before;
        synchronized(this) {
            probing=activeAttempt;
            if(probing==null||probing.peer!=peer)return false;
            before=probing.sppLoss;
        }
        com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager bt=Bridge.sBtcm;
        boolean live=bt!=null&&bt.IbtcmIsSppConnectedDevice(peer.address);
        if(!approvedNow(token,peer,bt)) { releaseFallback(peer);return false; }
        synchronized(this) {
            if(!validLocked(token)||activeAttempt!=probing||has(SEEN))return false;
            live=probing.proof(before,bt,live,monoNs())>0;
            probing.early=null;
        }
        if(live)Bridge.onSppUp(peer.address);
        else Bridge.scheduleSppConnect(peer.address);
        return true;
    }
    private boolean watchSelection(long token,Peer peer,boolean learned) {
        int delay;
        synchronized(this){delay=phase(20,learned?1:0,0,0);}
        if(delay>0&&postDelayedFor(token,7,peer,delay))return true;
        releaseFallback(peer);
        return false;
    }
    void releaseFallback(Peer peer) {
        synchronized(this) {
            // A queued cancel owns the disconnect and must still find its target.
            if(peer==null||blocked.containsKey(peer.key()))return;
            if(explicitConnect==peer) { explicitConnect=null;activeAttempt=null;pendingHandshake=null; }
            if(fallback==peer)fallback=null;
        }
        log("cp fallback refused");
    }
     
    void bootstrapOnce(long token,Peer peer) throws Exception {
        synchronized(this) {
            if(!validLocked(token)||peer==null||explicitConnect!=peer||has(SEEN)||fallback!=null)return;
            fallback=peer;
        }
        log("cp fallback started");
        try {
            if(!approvedNow(token,peer,Bridge.sBtcm)) { releaseFallback(peer);return; }
            int plan;
            synchronized(this) {
                if(!validLocked(token)||explicitConnect!=peer||has(SEEN)||fallback!=peer)return;
                plan=phase(FALLBACK,bits(Bridge.sSession,same(Bridge.sAddr,peer.address)),0,monoNs());
                if(plan<=0||plan==3) {
                    releaseFallback(peer);
                    if(plan==3)pendingHandshake=normal(Bridge.sAddr);
                    return;
                }
            }
            if(plan==1) { waitDetached(token,peer);return; }
            if(!watchSelection(token,peer,false))return;
            if(plan==2) { log("cp fallback waits for live attach");return; }
            if(bootstrapPeer(token,peer))log("cp fallback bootstrap requested");
        } catch(Exception error) { releaseFallback(peer);throw error; }
    }
    boolean takeExplicitDetachLocked() {
        return phase(DETACH,bits(Bridge.sSession,Bridge.sCpClient,Bridge.sUsb),0,0)==1;
    }
    private boolean wiredStopLocked() {
        return WirelessPolicy.decide(489,bits(closing,Bridge.sUsb,has(WIRED),active==null,
                explicitConnect!=null,has(STARTED)))==1;
    }
    void endWired(long token,int why) throws Exception {
        synchronized(this) { if(!validLocked(token)||!wiredStopLocked())return; }
        if(!activated())return;
        synchronized(this) { if(!validLocked(token)||!wiredStopLocked())return; }
        AutoCarPlay.onFinalized();
        synchronized(this) { if(!validLocked(token)||!wiredStopLocked())return; }
        CarPlayReturn result=service.disconnectCarPlay();
        log("wired cp disconnect requested for switch");
        stopLine(1,code(result),why);
    }
    void detachExplicit(long token) {
        if(!valid(token)||Bridge.sUsb)return;
        sendDetach();
        log("cp explicit finalize detaches active bt attach");
    }
    private boolean aaAbortAllowed(long token,int stage) {
        boolean aa=isAaProjectionActive();
        synchronized(this) {
            boolean allowed=stopStep(7,stage,bits(validLocked(token),Bridge.sUsb,has(WIRED),explicitConnect!=null,
                    connectRequest!=null,status3Confirmed(),has(STOPPING),has(FINALIZED),
                    freshBondSessionLocked(),aa),0)==1;
            if(allowed&&stage==0)requestStopLocked();
            return allowed;
        }
    }
    void abortUnsolicitedAa(long token,int why) throws Exception {
        if(!aaAbortAllowed(token,0))return;
        boolean accepted=false;
        try {
            AutoCarPlay.onFinalized();
            try { kr.danpung.cpc.DanpungTheme.cancelPreSession(); } catch(Throwable error) { log("theme unavailable"); }
            if(!aaAbortAllowed(token,1))return;
            int rc=code(service.disconnectCarPlay()),plan;
            stopLine(1,rc,why);
            synchronized(this) {
                plan=stopStep(8,rc,bits(validLocked(token),Bridge.sUsb,has(WIRED),has(FINALIZED),
                        explicitConnect!=null,connectRequest!=null),0);
            }
            accepted=plan==1;
            if(plan==2&&aaAbortAllowed(token,1)) {
                int result=stopDipoFallback();
                stopLine(4,result,why);
                accepted=result==0;
            }
        } finally {
            if(!accepted)synchronized(this) { if(validLocked(token))phase(CANCEL_STOP,0,0,0); }
        }
    }
    /** Same broadcast as Bridge.sendDetach (Bridge$6): the iAP2 server stops its BT session. */
    void sendDetach() {
        clearBtAttachPending();
        synchronized(this) {
            if(activeAttempt!=null)activeAttempt.early=null;
            if(pendingAttempt!=null)pendingAttempt.early=null;
        }
        Intent intent=new Intent("com.ev6.cpwl.BT_DETACHED");
        intent.setPackage("com.tcc.iap2server");intent.addFlags(0x10000000);
        ((Context)service).sendBroadcast(intent);
    }
     
    void resume(long token,Peer peer,int operation) throws Exception {
        if(!approvedNow(token,peer,Bridge.sBtcm)) { releaseFallback(peer);return; }
        int next;
        boolean own;
        synchronized(this) {
            Attempt request=activeAttempt;
            if(request==null||request.peer!=peer)return;
            own=fallback==peer;
            next=phase(21,bits(validLocked(token)&&explicitConnect==peer,
                    Bridge.sSession,request.detachTicket==queueToken&&normal(request.detachAddress).equals(normal(Bridge.sAddr)),
                    own,same(Bridge.sAddr,peer.address)),operation,0);
            if(next<=0) { releaseFallback(peer);return; }
            if(next==2)Bridge.sSession=false;
        }
        if(next>=9) {
            if(!postDelayedFor(token,next,peer,stopDelay(next,0)))releaseFallback(peer);
            return;
        }
        if(next==2)log("r4 detach not confirmed by iAP2; bridge attach flag released");
        if(!watchSelection(token,peer,false))return;
        if(bootstrapPeer(token,peer))log(own?"cp fallback bootstrap requested":"r4 explicit paired-peer bootstrap after detach");
    }
    private int stopStep(int event,int code,int proof,long bind) {
        return (int)WirelessPolicy.evaluate(660,event,code,proof,stopReceipt,managerBindGen,bind);
    }
    private synchronized int stopDelay(int operation,int proof) {
        return stopStep(10,operation,proof,0);
    }
    private boolean stopAuthorized(long token,Peer peer,long bind,boolean retry) {
        if(peer==null)return false;
        int profileNow=user();
        boolean bound=samePp(manager,bind);
        synchronized(this) {
            boolean holds=retry?stopLiveLocked(token,peer):validLocked(token);
            return stopStep(6,0,bits(holds&&!Bridge.sUsb&&!has(WIRED|FINALIZED),
                    profileNow==peer.user,bound),bind)==1;
        }
    }
    void disconnect(long token,Peer peer,int why) throws Exception {
        long binding=managerBindGen;
        if(!stopAuthorized(token,peer,binding,false))return;
        int claim;int[] ticket;
        boolean detach=false;
        synchronized(this) {
            claim=stopStep(9,0,bits(validLocked(token),Bridge.sUsb,has(WIRED),has(FINALIZED),
                    active==peer,explicitConnect==peer,has(STOPPING),stopPeer==peer&&stopGen==token,
                    active!=null,has(SEEN),fallback==peer),binding);
            if(claim<=0)return;
            ticket=stopReceipt;
            if((claim&2)!=0) {
                blocked.put(peer.key(),Boolean.TRUE);requestStopLocked();
                detach=takeExplicitDetachLocked();
                if((claim&4)!=0)blockedEnded=peer;
                if((claim&8)!=0) {
                    explicitConnect=null;activeAttempt=null;pendingHandshake=null;handshake=null;cancelTarget=peer;
                }
                if((claim&16)!=0)fallback=null;
            }
        }
        if(claim==1) { stopLine(8,-1,why);return; }
        resetCallStateCache();
        AutoCarPlay.onFinalized();
        if(detach) { sendDetach();log("cp explicit disconnect detaches active bt attach"); }
        if((claim&16)!=0)log("cp fallback cancelled");
        if((claim&8)!=0) {
            log("r4 explicit target cancelled before any native session; explicit lock released");
            try { kr.danpung.cpc.DanpungTheme.cancelPreSession(); } catch(Throwable error) { log("theme unavailable"); }
        }
        int expiry=stopDelay(15,claim);
        if(expiry>0)postDelayedFor(token,15,peer,expiry);
        if(!stopAuthorized(token,peer,binding,false)) {
            synchronized(this) { if(ticket==stopReceipt&&validLocked(token))phase(CANCEL_STOP,0,0,0); }
            return;
        }
        if(ticket!=stopReceipt)return;
        CarPlayReturn result;
        try { result=service.disconnectCarPlay(); }
        catch(Exception error) {
            synchronized(this) { if(ticket==stopReceipt&&validLocked(token))phase(CANCEL_STOP,0,0,0); }
            throw error;
        }
        int rc=code(result),plan=0;
        if(result!=CarPlayReturn.OK) {
            boolean allowed=stopAuthorized(token,peer,binding,false);
            synchronized(this) {
                if(ticket==stopReceipt&&validLocked(token)) {
                    plan=stopStep(0,rc,bits(allowed,stopPeer==null&&active==peer,
                            has(STARTED)&&!has(FINALIZED|WIRED)&&!Bridge.sUsb),binding);
                    if(plan>0) {
                        stopPeer=peer;stopWhy=why;stopGen=token;stopBind=binding;stopAt=System.nanoTime();
                    } else phase(CANCEL_STOP,0,0,0);
                }
            }
            log("native disconnect reported error; no end submitted");
        }
        stopLine(1,rc,why);
        if(plan<=0)return;
        if(plan==2&&!stopStock(token,peer,ticket))return;
        // No retry may be left armed without a matching terminal callback.
        for(int i=0;;i++) {
            int job;
            synchronized(this) {
                if(ticket!=stopReceipt||!stopLiveLocked(token,peer))return;
                job=stopStep(5,i,0,binding);
            }
            if(job<=0)return;
            int task=job&255;
            Work work=new Work(this,token,task,peer,0,ticket);
            if(worker==null||!worker.postDelayed(work,job>>>8)) {
                log("worker rejected delayed operation");
                if(task==13){stopDeadline(token,peer,ticket);return;}
            }
        }
    }
    /** CarPlayReturn as a number: 0 OK, the wrapper's own value otherwise, -1 none. getValue only off the OK path. */
    static int code(CarPlayReturn result) {
        if(result==null)return -1;
        if(result==CarPlayReturn.OK)return 0;
        try { return result.getValue(); } catch(Throwable error) { return -1; }
    }
    /** Holds the monitor. The ladder of this peer and generation, while its session still lives. */
    boolean stopLiveLocked(long token,Peer peer) {
        return accessLocked(567,token,bits(stopPeer!=null&&stopPeer==peer,stopGen==token,active==peer),0)==1;
    }
    void stopClearLocked() { stopPeer=null;stopGen=0L;stopBind=-1L;stopAt=0L;stopReceipt=new int[3]; }
    /** A generation bump (created, connect) or a stop made the ladder's work stale: one line, then nothing. */
    void stopDropped() {
        int[] ticket;
        synchronized(this) {
            if(stopPeer==null)return;
            ticket=stopReceipt;
        }
        stopLine(7,-1);
        synchronized(this) { if(ticket==stopReceipt)stopClearLocked(); }
    }
     
    void stopReregister(long token,Peer peer) {
        boolean go;
        synchronized(this) {
            go=stopStep(3,0,stopLiveLocked(token,peer)?7:0,stopBind)==1;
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
    private boolean stopStock(long token,Peer peer,int[] ticket) {
        boolean allowed=stopAuthorized(token,peer,stopBind,true);
        if(ticket!=stopReceipt)return false;
        int rc=allowed?stopDipoFallback():-1;
        stopLine(4,rc);
        if(rc==0)return ticket==stopReceipt;
        retireStop(ticket,token,peer);
        return false;
    }
    // A new request for the same peer and generation can have a different
    // receipt. Android IPC and log writes must stay outside this monitor.
    private synchronized void retireStop(int[] ticket,long token,Peer peer) {
        if(ticket==stopReceipt&&stopPeer==peer&&validLocked(token)) {
            phase(CANCEL_STOP,0,0,0);
            stopClearLocked();
        }
    }
    void stopRetry(long token,Peer peer) throws Exception {
        int[] receipt;
        long bind;
        synchronized(this) {
            if(stopStep(1,0,stopLiveLocked(token,peer)?7:0,stopBind)!=1)return;
            receipt=stopReceipt;bind=stopBind;
        }
        int rc=code(service.disconnectCarPlay());
        boolean allowed=stopAuthorized(token,peer,bind,true);
        int plan;
        synchronized(this) {
            if(receipt!=stopReceipt)return;
            plan=stopStep(2,rc,allowed&&stopLiveLocked(token,peer)?7:0,bind);
        }
        stopLine(plan>0?3:7,rc);
        if(plan==2)stopStock(token,peer,receipt);
    }
    /** Operation 13: no real end by STOP_DEADLINE_MS. No END: a later tap may start a new ladder. */
    void stopDeadline(long token,Peer peer,int[] ticket) {
        synchronized(this) {
            int facts=bits(validLocked(token),stopPeer!=null&&stopPeer==peer,stopGen==token,has(FINALIZED));
            if(ticket!=stopReceipt||stopStep(11,0,facts,0)!=1)return;
        }
        stopLine(6,-1);
        retireStop(ticket,token,peer);
    }

    void stopLine(int op,int ret) { stopLine(op,ret,stopWhy); }
    void stopLine(int op,int ret,int why) {
        if(!logOn())return;
        try {
            int[] row;
            synchronized(this) {
                row = new int[]{bits(stopPeer!=null,ctlSeen,has(STARTED),has(FINALIZED),active!=null,active==stopPeer,
                        Bridge.sSession,Bridge.sCpClient,Bridge.sCpConnected),
                        (int)(generation>>32),(int)generation,(int)(stopGen>>32),(int)stopGen,
                        stopReceipt[0],controllers.size(),WirelessPolicy.bounded(ctlEvent,0,3),(int)(ctlAt>>32),(int)ctlAt,
                        (int)(startedAt>>32),(int)startedAt,(int)(stopAt>>32),(int)stopAt};
                long seq=WirelessPolicy.evaluate(661,op,ret,why,row,System.nanoTime(),stopSequence);
                if(seq<=0)return;
                stopSequence=seq;
            }
            record(17,row);
        } catch(Throwable error) { }
    }
    /** Async notification from DanpungTheme when pre-SETUP 0x4301 fails or health guard trips.
     * Posts directly to worker without taking Owner's monitor (preserves Owner -> DanpungTheme -> Worker -> CpLayoutDiag). */
    public static void onThemeBootstrapFailed(boolean guardTripped) {
        DanpungProjectionOwner value=current;
        if(value==null)return;
        Handler h=value.worker;
        if(h==null)return;
        h.post(new Work(value,value.generation,guardTripped?OP_THEME_GUARD_TRIPPED:OP_THEME_BOOTSTRAP_FAIL,null,0,value.queueToken));
    }
    void detachHalfOpenThemeBootstrap(long token,int[] ticket,boolean guardTripped) {
        boolean detach=false;
        long nowNs=monoNs();
        synchronized(this) {
            int facts=bits(closing,Bridge.sUsb,Bridge.sCpClient,Bridge.sCpWireless,Bridge.sSession,
                    ticket!=queueToken,current!=this,generation!=token);
            if(phase(DROP_ATTACH,facts,bits(btAttachPending,guardTripped),nowNs)==1) {
                Bridge.sSession=false;
                detach=true;
            }
        }
        if(detach) {
            sendDetach();
            log(guardTripped?"cp theme guard tripped; detached half-open comp4 iap2"
                    :"cp theme bootstrap failed; detached half-open comp4 iap2");
        }
    }
    private static final int ENDS=32, RECHECK=64, NEED_TOKEN=128, REGISTER=256,
            REVOKE=512, CHECK_STOP=1024, REFRESH=2048;

    void run(long token,int operation,Peer peer,int why,long issued,int[] receipt) {
        int plan=WirelessPolicy.decide(895,operation,0,0,why,issued,0);
        if(plan<0)return;
        try {
            if((plan&RECHECK)!=0)recheckAmbiguousFinalize(token,null);
            if((plan&ENDS)!=0&&hasOwedEnds()) {
                try { if(register())drainOwedEnds((plan&REFRESH)!=0); }
                catch(Exception error) { scheduleEndRetry(null); }
            }
            if((plan&NEED_TOKEN)!=0&&!valid(token))return;
            if((plan&REGISTER)!=0&&!register()) { quiet(token,0);return; }
            // register() can call created() before it returns, on the same live service.
            int action;
            synchronized(this) {
                action=WirelessPolicy.decide(895,operation,1,bits(validLocked(token),receipt==stopReceipt,
                        current==this&&!closing),why,issued,managerBindGen);
            }
            if(action<0 || ((plan&CHECK_STOP)!=0&&(!stopAuthorized(token,peer,stopBind,true)||receipt!=stopReceipt)))return;
            switch(action) {
            case 0: case 6: retryDetails();publish(token,(plan&REFRESH)!=0);break;
            case 1: connect(token,peer);break;
            case 2: case 3: disconnect(token,peer,why);break;
            case 4: register();break;
            case 5: unregister();break;
            case 7: expire(token,peer);break;
            case 8: case 9: case 10: resume(token,peer,action);break;
            case 11: stopRetry(token,peer);break;
            case 13: stopDeadline(token,peer,receipt);break;
            case 14: stopReregister(token,peer);break;
            case 15: cancelExpire(token,peer);break;
            case 16: endWired(token,why);break;
            case 17: detachExplicit(token);break;
            case 18: abortUnsolicitedAa(token,why);break;
            case OP_END_RETRY: reconcileOwedEnds(token,receipt);break;
            case OP_RECHECK_FINALIZE: recheckAmbiguousFinalize(token,receipt);break;
            case OP_THEME_BOOTSTRAP_FAIL: case OP_THEME_GUARD_TRIPPED:
                detachHalfOpenThemeBootstrap(token,receipt,action==OP_THEME_GUARD_TRIPPED);break;
            case OP_RETURN_SPP: tryReturnSpp(peer,receipt);break;
            }
        } catch(Exception error) { log("operation unavailable; no synthetic completion"); }
        finally { if((plan&REVOKE)!=0)revokePendingByPeer(peer); }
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
            clearWirelessReservationsLocked();
            blockedEnded=null;
            retiring.clear();owedEnds.clear();
            owedRetry=currentRetry=null;
            phase(CLOSED,0,0,0);
            resetEndLocked(-1);
            stopClearLocked();
        }
        if(!postFor(generation,5,null))unregister();
    }
    void unregister() {
        synchronized(this) {
            if(!receiverRegistered)return;
            receiverRegistered=false;
        }
        try { service.unregisterReceiver(bonds); }
        catch(Exception error) { log("receiver removal unavailable"); }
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
            int action=WirelessPolicy.decide(822,state,previous);
            if(action<=0)return;
            int user=-1;
            if(action==2)try { user=owner.user(); } catch(Exception error) { user=-1; }
            boolean armed=false,rebootstrap=false;
            synchronized(owner) {
                if(!owner.alive())return;
                if(action==1) {
                    if(owner.freshBondAddr!=null&&same(owner.freshBondAddr,address))owner.clearFreshBondLocked();
                    owner.deleted.put(address,Boolean.TRUE);
                    if(owner.pendingAttempt!=null&&same(owner.pendingAttempt.peer.address,address)) {
                        owner.pendingAttempt=null;owner.connectRequest=null;
                    }
                    if(owner.deferredAttempt!=null&&same(owner.deferredAttempt.peer.address,address)) {
                        owner.deferredAttempt=null;
                    }
                    if(owner.active!=null&&same(owner.active.address,address))peer=owner.active;
                    else if(owner.explicitConnect!=null&&same(owner.explicitConnect.address,address))peer=owner.explicitConnect;
                } else {
                    owner.deleted.remove(address);
                    if(owner.blockedEnded!=null&&same(owner.blockedEnded.address,address))owner.blockedEnded=null;
                    java.util.Iterator<String> keys=owner.blocked.keySet().iterator();
                    while(keys.hasNext())if(keys.next().endsWith(":"+address))keys.remove();
                    java.util.Iterator<Peer> peers=owner.known.values().iterator();
                    while(peers.hasNext())if(same(peers.next().address,address))peers.remove();
                    owner.clearFreshBondLocked();
                    long now=monoNs();
                    int facts=bits(BluetoothAdapter.checkBluetoothAddress(address),
                            same(owner.refusedAutoAddr,address),owner.refusedAutoUser==user);
                    int result=WirelessPolicy.decide(823,facts,user,0,0,now,owner.refusedAutoAtNs);
                    if(result<0)return;
                    armed=(result&1)!=0;rebootstrap=(result&4)!=0;
                    if(armed) { owner.freshBondAddr=address;owner.freshBondUser=user;owner.freshBondAtNs=now; }
                    if((result&2)!=0) {
                        owner.refusedAutoAddr=null;owner.refusedAutoUser=-1;owner.refusedAutoAtNs=0L;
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
            if(refers(initialNightModePreArmed,dipoService))initialNightModePreArmed=null;
        }
    }
    /** Called in DipoService.W(I)V right before registerVideoSetupListener() so the
     * synchronous onDimChanged() inside W(I)V bypasses stock's stale hJ duplicate SKIP once. */
    public static void cpPrepareInitialNightMode(Object dipoService) {
        if(dipoService==null)return;
        java.lang.ref.WeakReference<Object> ref=new java.lang.ref.WeakReference<Object>(dipoService);
        synchronized(APPEARANCE_LOCK) {
            initialNightModeService=initialNightModePreArmed=ref;
        }
        AppearanceSample s=AppearanceSample.read(ref,null);
        if(s==null)return;
        int[] r=appearance(s.car,sysProp(PROP_APPEARANCE),sysProp(PROP_APPEARANCE_SET));
        if(r!=null)emitCpDim(4,s.dim,s.illum,s.car,r[0],r[2],r[1],0);
    }
    static void armInitialNightModeOnActivated(Object dipoService) {
        if(dipoService==null)return;
        synchronized(APPEARANCE_LOCK) {
            if(refers(initialNightModePreArmed,dipoService)) {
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
        if(!refers(initialNightModeService,service))return false;
        synchronized(APPEARANCE_LOCK) {
            if(!refers(initialNightModeService,service))return false;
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
    static int mapDiagProfile() {
        return kr.danpung.cpc.CpAppearance.mapDiagProfile(sysProp(PROP_MAP_DIAG),sysProp(PROP_APPEARANCE_SET));
    }
    /** cptheme_neg prof= records the Java setting at onSessionStarted. The applied S2 profile is
     * cpinfo_appear prof=, latched separately by libDCarPlay.so. The end record reports the same
     * Java value for its own generation even if sys.danpung.cpmap.diag changed in the meantime. */
    static final class ThemeNegProf {
        private final int[] profile=new int[3];
        synchronized int start(long gen,int current) {
            return (int)kr.danpung.usbexisting.WirelessPolicy.evaluate(915,1,current,0,profile,gen,0);
        }
        synchronized int of(long gen,int current) {
            return (int)kr.danpung.usbexisting.WirelessPolicy.evaluate(915,0,current,0,profile,gen,0);
        }
    }
    final ThemeNegProf themeProfile=new ThemeNegProf();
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
        return new ThemeNegEnd(this,generation,themeProfile.of(generation,mapDiagProfile()));
    }
    private static boolean refers(java.lang.ref.WeakReference<Object> ref,Object svc) {
        return ref!=null&&ref.get()==svc;
    }
    /** The declared type of DipoService's night-mode sender (fH on V039, fI on V040). */
    static final String NIGHT_SENDER="com.daudio.app.dipo.e.b";
    /** The car's own value at the last DipoService.setNightMode: -1 unknown, 0 day, 1 night. */
    static volatile int cpCarNight=-1;
    /** Monotonic generation incremented under APPEARANCE_LOCK on every cpCarNight update/clear. */
    static long cpCarNightSeq;
    static final ThreadLocal<Long> pushExpectedCarNightSeq=new ThreadLocal<Long>();
    static volatile int appearancePushes;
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
    private static synchronized int nextCpDimSeq() {
        return cpDimSeq=WirelessPolicy.nextSequence(cpDimSeq,999999);
    }
    private static synchronized int nextCpThemeNegSeq() {
        return cpThemeNegSeq=WirelessPolicy.nextSequence(cpThemeNegSeq,999999);
    }

    static int[] readVehicleDim() {
        VehicleDimProbe probe=testVehicleDimProbe;
        if(probe==null)return WirelessPolicy.videoSetup(null);
        try {
            int[] v=probe.read();
            if(v!=null)return WirelessPolicy.videoSetup(v);
        } catch(Throwable ignored) {}
        return new int[]{-1,-1,-1};
    }
    static void emitCpDim(int src,int dim,int illum,int raw,int pol,int set,int eff,int skip) {
        try {
            record(18,nextCpDimSeq(),src,dim,illum,raw,pol,set,eff,skip);
        } catch(Throwable ignored) { }
    }
    /** Snapshot one bounded record. Rust also validates the sender's actual reply. */
    private static long themeRecord(java.io.File file,int op,long now) {
        if(file==null||!file.isFile())return -1;
        java.io.DataInputStream in=null;
        byte[] buf=null;
        try {
            long len=file.length();
            if(len<=0L||len>(op==40?512L:256L))return -1;
            buf=new byte[(int)len];
            in=new java.io.DataInputStream(new java.io.FileInputStream(file));
            in.readFully(buf);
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
        DanpungProjectionOwner owner=current;
        int mode=mapDiagProfile();
        emitThemeNeg(svcObj,sessGen,owner==null?mode:owner.themeProfile.of(sessGen,mode));
    }
    static void emitThemeNeg(Object svcObj,long sessGen,int profile) {
        try {
            java.io.File dir=testThemeFilesDir;
            if(dir==null&&svcObj instanceof Context) {
                try { dir=((Context)svcObj).getFilesDir(); } catch(Throwable ignored) { }
            }
            if(dir==null)dir=new java.io.File("/data/data/com.daudio.app.dipo/files");
            int[] io={nextCpThemeNegSeq(),profile,WirelessPolicy.bounded(sessGen,0,99999999),0,0,0,0,0,0,0};
            long request=-1,setup=-1;
            if(dir!=null&&dir.isDirectory()) {
                String[] names={"danpung-theme.ready","danpung-theme.reply","danpung-theme.gate",
                        "cpc-airplay","danpung-theme.appearance","danpung-theme.latch"};
                for(int i=0;i<names.length;i++) {
                    java.io.File file=new java.io.File(dir,names[i]);
                    if(!file.isFile())continue;
                    io[5]|=1<<i;
                    if(i==1)io[7]=themeRecord(file,40,0)==1?1:0;
                    if(i==2)io[3]=themeRecord(file,41,android.os.SystemClock.uptimeMillis()/1000L)==1?1:0;
                }
                request=themeRecord(new java.io.File(dir,"danpung-theme.req"),42,0);
                setup=themeRecord(new java.io.File(dir,"danpung-cpc.setup"),43,0);
            }
            if(WirelessPolicy.evaluate(62,0,0,0,io,request,setup)==0)record(19,io);
        } catch(Throwable ignored) { }
    }
    /** Automatic day/night in S1/S2 or in a bound signal-only S0 session. */
    static boolean appearanceManagesAuto() {
        return kr.danpung.cpc.CpAppearance.managesAuto();
    }

    /** {policy, effective night, setting, test phase} from CpAppearance, with the older three fields accepted. */
    static int[] appearance(int carNight,String policyRaw,String overrideRaw) {
        try { return kr.danpung.cpc.CpAppearance.resolve(carNight,policyRaw,overrideRaw); }
        catch(Throwable unavailable) { return null; }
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
                boolean same=refers(cpCarNightService,dipoService);
                int flags=bits(same,cpCarNight>=0,expectedPushSeq!=null,
                        expectedPushSeq!=null&&cpCarNightSeq!=expectedPushSeq.longValue());
                int watch=bits(appearanceWatch!=null,appearanceWatch!=null&&appearanceWatch.service.get()==dipoService,
                        refers(initialNightModePreArmed,dipoService));
                int action=WirelessPolicy.decide(460,flags,cpCarNight,car,watch);
                if(action==1)car=cpCarNight;
                if(action>=0&&(action&2)!=0) {
                    changed=(action&4)!=0;
                    cpCarNight=car;
                    cpCarNightSeq++;
                    if(!same)cpCarNightService=new java.lang.ref.WeakReference<Object>(dipoService);
                }
            }
            int[] r=appearance(car,sysProp(PROP_APPEARANCE),sysProp(PROP_APPEARANCE_SET));
            if(r!=null) {
                int action=WirelessPolicy.decide(461,changed?1:0,r[0],testPhase(r),
                        changed&&appearanceManagesAuto()?1:0);
                if(action==1)queueAutoAppearancePush(dipoService);
                int skip=action==2?1:0;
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
        if(!refers(cpCarNightService,dipoService)) {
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
            if(svc==null||(refers(pendingAppearanceActivation,svc)))
                pendingAppearanceActivation=null;
            if(svc==null||(refers(initialNightModeService,svc)))
                initialNightModeService=null;
            if(svc==null||(refers(initialNightModePreArmed,svc)))
                initialNightModePreArmed=null;
            if(svc==null||(refers(cpCarNightService,svc))) {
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
    // Short-lived snapshot. Neither the watcher nor a queued Handler
    // message holds a strong reference to the service across a sleep.
    private static final class AppearanceSample {
        final Object service;
        int car,dim=-1,illum=-1;
        long seq;
        AppearanceSample(Object target) {
            service=target;
            car=refers(cpCarNightService,target)?cpCarNight:-1;
            seq=cpCarNightSeq;
        }
        static AppearanceSample read(java.lang.ref.WeakReference<Object> ref,AppearanceWatch watch) {
            AppearanceSample value;
            synchronized(APPEARANCE_LOCK) {
                Object target=ref.get();
                if(target==null||!current(ref,watch))return null;
                value=new AppearanceSample(target);
            }
            if(value.car>=0)return watch==null?null:value;
            int[] probe=readVehicleDim();
            synchronized(APPEARANCE_LOCK) {
                if(!current(ref,watch))return null;
                boolean same=refers(cpCarNightService,value.service);
                int action=WirelessPolicy.decide(786,bits(cpCarNightSeq==value.seq,same),cpCarNight,probe[0]);
                if(action<0 || watch==null&&action!=2)return null;
                if(action==0)value.car=same?cpCarNight:-1;
                else {
                    value.dim=probe[1];value.illum=probe[2];
                    if(action==2) {
                        cpCarNight=value.car=probe[0];
                        cpCarNightSeq++;
                        cpCarNightService=ref;
                    }
                }
                value.seq=cpCarNightSeq;
                return value;
            }
        }
        private static boolean current(java.lang.ref.WeakReference<Object> ref,AppearanceWatch watch) {
            return watch==null ? initialNightModePreArmed==ref : appearanceWatch==watch;
        }
        void report(int source,int[] r,boolean sent) {
            if(sent)emitCpDim(source,dim,illum,car,r[0],r[2],r[1],0);
            else emitCpDim(source,dim,illum,car,r[0],r[2],r[1],1);
            appearanceDiag(r[0],car,r[1],r[2]);
        }
    }
    /** Polls the policy and the bench override once a second; holds the service only weakly. */
    static final class AppearanceWatch extends Thread {
        final java.lang.ref.WeakReference<Object> service;
        String policyRaw,overrideRaw;
        final int[] cursor={-1,-1,0};
        boolean pushQueued;
        AppearanceWatch(Object svc,String policyRaw,String overrideRaw) {
            super("danpung-cpappear");
            service=new java.lang.ref.WeakReference<Object>(svc);
            this.policyRaw=policyRaw;this.overrideRaw=overrideRaw;
            setDaemon(true);
        }
        AppearanceSample sample() { return AppearanceSample.read(service,this); }
        // Serialized by APPEARANCE_LOCK. Rust retains the committed
        // phase, last effective reading and any undelivered first push.
        private int receipt(int event,int facts,int[] resolved) {
            return (int)WirelessPolicy.evaluate(463,event,facts,testPhase(resolved),cursor,
                    resolved==null?-2:resolved[1],0);
        }
        private void initialize() {
            AppearanceSample sample=sample();
            if(sample==null)return;
            String policy,override;
            synchronized(APPEARANCE_LOCK) { policy=policyRaw;override=overrideRaw; }
            int[] r=appearance(sample.car,policy,override);
            if(r==null)return;
            int flags=bits(r[0]!=0,present(override)||appearanceManagesAuto());
            boolean queued;
            synchronized(APPEARANCE_LOCK) {
                if(!appearanceLive(this))return;
                queued=receipt(0,flags|(sample.seq==cpCarNightSeq?4:0),r)==1&&queuePushLocked();
            }
            sample.report(2,r,queued);
        }
        @Override public void run() {
            try {
                initialize();
                int interval=WirelessPolicy.decide(464,0,0,0,0,0,0);
                while(interval>0&&appearanceLive(this)) {
                    Thread.sleep(interval);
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
                raw=refers(cpCarNightService,svc)?cpCarNight:-1;
                seq=cpCarNightSeq;
                previousPhase=cursor[0];
                selectionChanged=!p.equals(policyRaw)||!o.equals(overrideRaw);
            }
            // VideoSetup or the shared ten-second phase can change without a dim callback.
            // Test phase is resolved even when the car is in day mode, missing, or the saved choice is fixed.
            int[] resolved=appearanceManagesAuto()||previousPhase>=0?appearance(raw,p,o):null;
            int phase=testPhase(resolved);
            // Keep the OEM night callback from racing the theme worker's next refresh.
            // No extra polling and no binder/file work on the main thread or under the lock.
            if(WirelessPolicy.decide(459,phase,previousPhase,selectionChanged?1:0)==1) {
                try {
                    kr.danpung.cpc.CarPlayPolicy.refreshAppearance();
                } catch(Throwable unavailable) { /* continue with the OEM sender */ }
            }
            synchronized(APPEARANCE_LOCK) {
                if(!appearanceLive(this)||service.get()==null)return false;
                int flags=bits(false,!p.equals(policyRaw)||!o.equals(overrideRaw),seq==cpCarNightSeq,
                        resolved!=null&&resolved[0]==0);
                int plan=receipt(1,flags,resolved);
                if(plan<0)return false;
                boolean post=plan==1;
                if(post && (!queuePushLocked()||receipt(2,flags,resolved)!=0))return false;
                policyRaw=p;overrideRaw=o;
                return post;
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
            return receipt(4,0,null)==0;
        }
    }
    /** "2 pid mode setting" in DiPO's files folder (hooks.c DIR) through the theme's single locked writer, by name. */
    static void publishAppearanceRecord(Object svc,int eff,int setting) {
        try {
            java.io.File dir=((Context)svc).getFilesDir();
            kr.danpung.cpc.DanpungTheme.publishAppearance(dir,eff,setting);
        } catch(Throwable unavailable) { }
    }
    static final class AppearancePush implements Runnable {
        final AppearanceWatch watch;
        final int cycle;
        AppearancePush(AppearanceWatch watch) {
            this.watch=watch;
            cycle=WirelessPolicy.powerCycle();
        }
        // Read properties outside the owner monitor. 1 continues, 2 takes a
        // fresh sample. Other outcomes wait for a newer post or a live poll.
        private int gate(int pass,AppearanceSample sample,boolean retry) {
            boolean stopped="1".equals(sysProp("sys.danpung.accstop"));
            int power=WirelessPolicy.powerCycle();
            synchronized(APPEARANCE_LOCK) {
                int action=WirelessPolicy.decide(788,bits(appearanceLive(watch),stopped,
                        retry||sample!=null&&sample.seq!=cpCarNightSeq),pass,cycle,power);
                if(action==4 || action==3&&!watch.queuePushLocked())watch.receipt(5,0,null);
                return action;
            }
        }
        @Override public void run() {
            try {
                synchronized(APPEARANCE_LOCK) { watch.pushQueued=false; }
                for(int pass=0;gate(pass,null,false)==1;pass++) {
                    AppearanceSample s=watch.sample();
                    if(s==null)return;
                    int[] r=appearance(s.car,sysProp(PROP_APPEARANCE),sysProp(PROP_APPEARANCE_SET));
                    if(r==null)return;
                    boolean sent=false;
                    if(r[1]>=0) {
                        int next=gate(pass,s,false);
                        if(next==2)continue;
                        if(next!=1)return;
                        publishAppearanceRecord(s.service,r[1],r[2]);
                        next=gate(pass,s,false);
                        if(next==2)continue;
                        if(next!=1)return;
                        int result=s.car>=0?pushNightModeChecked(s.service,s.car==1,r[1]==1,s.seq)
                                :pushSenderNightMode(s.service,r[1]==1)?1:0;
                        sent=result>0;
                        if(sent)countAppearancePush();
                        next=gate(pass,s,result<0);
                        if(next==2)continue;
                        if(next!=1)return;
                    }
                    synchronized(APPEARANCE_LOCK) {
                        if(!appearanceLive(watch))return;
                        watch.receipt(3,bits(watch.pushQueued,sent,cpCarNightSeq==s.seq),r);
                    }
                    s.report(3,r,sent);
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
            kr.danpung.cpc.CarPlayPolicy.kickUiSync();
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
            kr.danpung.cpc.CarPlayPolicy.kickUiSync();
            return true;
        } catch(Throwable unavailable) { return false; }
    }
    /** sys.danpung.cpappear: v1;policy;carNight;eff;setting;pushes (digits, v, ';' and '-' only). */
    static void appearanceDiag(int policy,int car,int eff,int setting) {
        int pushes=appearancePushes;
        try {
            Class.forName("android.os.SystemProperties").getMethod("set",String.class,String.class)
                    .invoke(null,PROP_APPEARANCE_DIAG,kr.danpung.cpc.CpAppearance.diag(policy,car,eff,setting,pushes));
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
                int bt=btCall(read(ds,"gi",svc));
                int facts=bits(read(ds,"at",null)==svc,Boolean.valueOf(stopped).equals(read(ds,"iD",svc)),
                        boolMethod(value(svc,"fP"),"isFrontViewOn",true));
                return WirelessPolicy.decide(811,facts,bt)==1;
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
        private static Object value(Object svc,String name) {
            try { return field(svc,name); }
            catch(Throwable unavailable) { return null; }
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
            boolean stopping="1".equals(sysProp(PROP_CP_STOPPING));
            DanpungProjectionOwner o=current;
            if(o==null)return stopping;
            synchronized(o) {
                int facts=bits(stopping,o.has(STOPPING),o.stopPeer!=null,o.cancelTarget!=null);
                return WirelessPolicy.decide(810,facts,0,0,0,o.aaSuppressedGen,o.generation)!=0;
            }
        }
        public boolean isPowerOff(Object svc) { return boolMethod(svc,"isPowerOff",true); }
        public boolean isScreenOn(Object svc) {
            Object modes=value(svc,"fI");
            return boolMethod(modes==null?svc:modes,"isScreenOn",false);
        }
        public boolean isRearViewOn(Object svc) { return boolMethod(value(svc,"fI"),"isRearViewOn",true); }
        public int getPhoneCall(Object svc) { return intMethod(value(svc,"dY"),"getPhoneCall",-1); }
        public int getCallStatus(Object svc) { return intMethod(value(svc,"dY"),"getCallStatus",-1); }
        public boolean isSiri(Object svc) { return boolMethod(svc,"ew",true); }
        public boolean isVuiActive(Object svc) {
            return boolMethod(value(svc,"iq"),"nC",false)||boolMethod(value(svc,"in"),"it",false);
        }
        public boolean isSoundSettingsFocused(Object svc) { return boolMethod(svc,"dO",true); }
        public int getScreen(Object svc) { return intMethod(value(svc,"dY"),"getScreen",-1); }
        public int getMainAudio(Object svc) { return intMethod(value(svc,"dY"),"getMainAudio",-1); }
        public boolean isMusicPlaying(Object svc) { return Boolean.TRUE.equals(value(svc,"go")); }
        public String foregroundActivity(Object svc) {
            try {
                android.app.ActivityManager am=(android.app.ActivityManager)((Context)svc).getSystemService("activity");
                java.util.List<android.app.ActivityManager.RunningTaskInfo> tasks=am.getRunningTasks(1);
                if(tasks==null||tasks.isEmpty())return null;
                android.content.ComponentName top=tasks.get(0).topActivity;
                return top==null?null:top.getClassName();
            } catch(Throwable error) { return null; }
        }
        public int vehicleAudioMode(Object svc) { return intMethod(value(svc,"fI"),"getCurrentMode",-1); }
        public void startDipoActivity(Object svc,int mode) {
            if(svc==null)return;
            try {
                long gen;
                synchronized(AutoCarPlay.class) { gen=AutoCarPlay.cpSessionGen; }
                try { svc.getClass().getMethod("Z",Integer.TYPE).invoke(svc,Integer.valueOf(mode)); }
                catch(Throwable failed) { WirelessPolicy.trace(12,gen,12);return; }
                AutoCarPlay.schedule(this,svc,gen,AutoCarPlay.STAGE_CHECK_FRONT);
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
                byte[] row=WirelessPolicy.packet(731,(int)nonce,(int)(nonce>>>32),0,new byte[0]);
                if(row==null)return null;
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
                    byte[] value=WirelessPolicy.packet(731,(int)nonce,(int)(nonce>>>32),attempt+1,row);
                    if(value==null)return null;
                    java.nio.ByteBuffer b=java.nio.ByteBuffer.wrap(value);
                    int offer=b.getInt();
                    if(offer!=0)return new ScreenSample(offer,b.getInt(),b.getInt());
                    Thread.yield();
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
        return accessLocked(563,gen,bits(screenGeneration==gen,stopPeer==null,
                cancelTarget==null,aaSuppressedGen!=gen),screenOffer)==1;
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
        return screenBlock(settings,music,null,null);
    }

    /** A late failed/finalized callback may only retire an older connection.
     * Do not wait for DiPO foreground or status publication to keep the new
     * registration. Delivery still checks labSession and labForeground. */
    public static boolean labAttached(Object cp) {
        DanpungProjectionOwner value=current;
        if(value==null || value.service!=cp)return false;
        synchronized(value) {
            int facts=bits(current==value,value.has(STARTED),value.has(WIRED),value.has(FINALIZED),value.closing);
            return WirelessPolicy.decide(812,facts)==1;
        }
    }

    /** The manager covers the projection at reservation time. Bind delivery to
     * the same wireless session and independently require the screen at send. */
    // Fingerprint only. The foreground check separately proves active wireless
    // ownership. Reading this must not take a second monitor during native input.
    public static long knobGeneration() { return AutoCarPlay.cpSessionGen; }

    public static long labSession(Object cp) {
        synchronized(AutoCarPlay.class) {
            DanpungProjectionOwner owner=current;
            long gen=AutoCarPlay.cpSessionGen;
            Object svc=AutoCarPlay.liveService;
            int facts=bits(owner!=null&&cp!=null&&owner.service==cp,svc!=null,AutoCarPlay.currentSessionLocked(svc,gen));
            return WirelessPolicy.decide(813,facts,AutoCarPlay.liveTransport)==1?gen:0L;
        }
    }

    /** CP-only bridge. The direct map command is scheduled by the session owner in DCarPlay. */
    public static int labZoom(Object cp, int direction) throws Exception {
        if (!labForeground(null, cp)) return 0;
        return ((Integer) Class.forName("kr.danpung.dnative.DCarPlayBridge")
                .getMethod("mapZoom", Integer.TYPE).invoke(null, direction)).intValue();
    }

    /** A map key must belong to both live service instances. Never request a screen. */
    public static boolean labForeground(Object svc,Object cp) {
        if(cp==null)return false;
        // Destination delivery has the CarPlay service only. Capture the live
        // DiPO peer under its own monitor and verify both again in screenBlock.
        if(svc==null)synchronized(AutoCarPlay.class) { svc=AutoCarPlay.liveService; }
        return svc!=null && screenBlock(false,false,svc,cp)==0;
    }

    private static int displayGuard(AutoCarPlayOps auto,Object svc,boolean settings,boolean music,
                                    boolean stopped,boolean task) {
        int observed=bits(auto.isActivated(svc),((ScreenOps)auto).videoSafe(svc,stopped),
                DIPO_ACTIVITY.equals(auto.foregroundActivity(svc)),isAaProjectionActive(),
                music,music&&AutoCarPlay.resumeMusic(auto,svc));
        int mode=task?-1:auto.getScreen(svc);
        return WirelessPolicy.decide(538,observed,AutoCarPlay.blockedBy(auto,svc,settings),mode,task?1:0);
    }
    private static int screenBlock(boolean settings,boolean music,Object expectedSvc,Object expectedCp) {
        try {
            DanpungProjectionOwner owner=current;
            AutoCarPlayOps auto=AutoCarPlay.ops;
            if(owner==null || !(auto instanceof ScreenOps) ||
                    (expectedCp!=null && owner.service!=expectedCp))return 1;
            long gen=owner.generation, session;
            Object svc;
            synchronized(AutoCarPlay.class) {
                session=AutoCarPlay.cpSessionGen;
                svc=AutoCarPlay.liveService;
                if(svc==null || (expectedSvc!=null && expectedSvc!=svc) || AutoCarPlay.liveTransport!=1 ||
                        !AutoCarPlay.currentSessionLocked(svc,session))return 1;
            }
            synchronized(owner) { if(!owner.screenLiveLocked(gen))return 1; }
            ScreenSample sample=((ScreenOps)auto).video(gen);
            int guard=displayGuard(auto,svc,settings,music,false,false);
            if(guard!=0)return guard>0?guard:1;
            if(sample==null||WirelessPolicy.decide(539,0,sample.flags,sample.stream)!=1)return 3;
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
            if(read(task.svc.getClass(),"jV",task.svc)!=listener)return false;
            ScreenSample sample=task.sample(step);
            if(sample==null||WirelessPolicy.decide(539,1,sample.flags,task.auto.getScreen(task.svc),
                    task.taking?1:0)!=1)return false;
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
            ScreenSample s=((ScreenOps)auto).video(gen);
            if(s==null||displayGuard(auto,svc,false,false,false,false)!=0)return false;
            synchronized(owner) {
                return owner.screenLiveLocked(gen) && s.offer==owner.screenOffer &&
                        WirelessPolicy.decide(539,0,s.flags,s.stream,previous)==1;
            }
        } catch(Throwable unavailable) {return false;}
    }
    public static void screenTimeout(Object listener) {screenCallback(listener,1);}
    public static void screenStopped(Object listener) {screenCallback(listener,2);}
    public static void screenDecodeFailure(CarPlayService service, int error) {
        if (WirelessPolicy.decide(539,2,error)!=1) return;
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
        if(s==null || s.stream<=0 || queue==null)return;
        if(displayGuard(auto,svc,false,false,event!=3,false)!=0)return;
        long now=monoNs();
        synchronized(this) {
            if(!screenLiveLocked(gen)||s.offer!=screenOffer || s.stream<=lastScreenAttempt)return;
            ScreenTask old=screenTask;
            int stage=old==null||old.stream!=s.stream?-1:old.stage;
            int action=WirelessPolicy.decide(110,event,s.flags,stage,
                    old!=null&&old.svc==svc&&old.offer==s.offer?1:0,
                    old==null?-1:now-old.since,lastKeyNs<0?Long.MAX_VALUE:now-lastKeyNs);
            if(action<0)return;
            if((action&255)==ScreenTask.TAKE)lastScreenAttempt=s.stream;
            else {
                cancelScreenLocked();
                screenTask=new ScreenTask(this,svc,gen,s,queue,auto,ops,now);
                if((action&255)==ScreenTask.KEYFRAME)lastKeyNs=now;
            }
            screenTask.transitionLocked(action);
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
        int stage, attempts;
        boolean taking,heldEcho;
        ScreenTask(DanpungProjectionOwner o,Object d,long g,ScreenSample s,Handler h,AutoCarPlayOps a,ScreenOps api,long t) {
            owner=o;svc=d;gen=g;offer=s.offer;stream=s.stream;queue=h;auto=a;ops=api;since=t;
        }
        boolean current(int step) {
            long now=monoNs();
            synchronized(owner) {
                int facts=bits(owner.screenTask==this,AutoCarPlay.ops==auto,owner.screenLiveLocked(gen),stage==step);
                return WirelessPolicy.decide(814,facts,0,0,0,now,since)==1;
            }
        }
        void scheduleLocked(long delay) {
            queue.removeCallbacks(this);
            if(!queue.postDelayed(this,delay))owner.cancelScreenLocked();
        }
        ScreenSample sample(int step) {
            if(!current(step))return null;
            ScreenSample s=ops.video(gen);
            if(s==null||s.offer!=offer||s.stream!=stream)return null;
            return displayGuard(auto,svc,false,false,step!=KEYFRAME,true)==0?s:null;
        }
        boolean allowed(int step) {
            ScreenSample s=sample(step);
            return s!=null && WirelessPolicy.decide(111,step,s.flags,auto.getScreen(svc),taking?1:0)==1
                    && current(step);
        }
        void complete() {
            synchronized(owner){if(owner.screenTask==this)owner.cancelScreenLocked();}
        }
        void transitionLocked(int action) {
            stage=action&255;
            scheduleLocked(action>>>8);
        }
        public void run() {
            try {
                int step;
                synchronized(owner){step=stage;}
                if(!current(step)||step==WAIT_STOP){complete();return;}
                if(step==REENTER&&!allowed(step)) {
                    ScreenSample s=sample(step);
                    int mode=auto.getScreen(svc);
                    synchronized(owner) {
                        int plan=WirelessPolicy.decide(112,s==null?-1:s.flags,mode,attempts);
                        if(plan>=0&&current(step)) {
                            attempts=plan>>>16;
                            transitionLocked(plan&65535);
                            return;
                        }
                    }
                    complete();return;
                }
                if(!allowed(step)){complete();return;}
                if(step==TAKE)synchronized(owner){if(!current(step))return;taking=true;}
                boolean accepted=ops.videoCommand(this,step);
                auto.log("cp video command="+step+" submitted="+(accepted?1:0));
                int next=WirelessPolicy.decide(113,step,accepted?1:0);
                synchronized(owner) {
                    if(next>=0&&current(step)){transitionLocked(next);return;}
                }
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
            if(stage==AutoCarPlay.STAGE_ENTER||stage==AutoCarPlay.STAGE_FIRST_FRAME_RETRY)
                AutoCarPlay.runEnter(service,gen,stage==AutoCarPlay.STAGE_FIRST_FRAME_RETRY);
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
        static final int STAGE_ENTER=1;
        static final int STAGE_PLAY=2;
        static final int STAGE_PLAY_RETRY=3;
        static final int STAGE_PLAY_SCREEN=4;
        static final int STAGE_FIRST_FRAME_RETRY=5, STAGE_CHECK_FRONT=6;
        // Scalar commands shared with d-wireless/wireless_cp.rs.
        static final int ACTIVATION=25, LIVE=21, FIRST_FRAME=24;
        static final int REPEATED_WIRELESS=2, REPEATED=1, RESUME=4;
        static final int ALLOW=1, CLOSE=2, DEFER=3, OBSERVE=4;
        private static final int SAMPLE=11, FOCUS=12, MAIN=13, REQUEST_MAIN=14,
                CONFIRM=15, PLAY=16, FINISH=17, ALREADY=18, TEARDOWN=19, HELD=20;
        static final int FRAME_WAIT=1, FRAME_READY=2;
        static final AutoCarPlayOps DEFAULT_OPS=new AutoCarPlayReflect();
        static volatile AutoCarPlayOps ops=DEFAULT_OPS;
        static volatile long cpSessionGen;
        static final int SCREEN=2, AUDIO_FOCUS=4, PLAYING=8, REQUESTED=64;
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
            if(!currentSessionLocked(svc,gen))return;
            int next=WirelessPolicy.decide(28,sessionFacts,mask,facts);
            if(next>=0)publishLocked(next);
        }
        static synchronized boolean autoAllowed(Object svc,long gen) {
            return WirelessPolicy.decide(29,currentSessionLocked(svc,gen)?1:0,liveTransport,
                    liveTransport==1&&WirelessPolicy.permitsAuto(1,sessionPower)?1:0)==1;
        }
        // Rust owns the window, MainAudio reservation and pending Binder result.
        static int[] playback;
        private static final int OPEN=0,CANCEL=1,CHECK=2,ARM=4,CONSUME=5,DONE=7,DELAY=10;
        static Object liveService;
        static int liveTransport=-1;
        static Object liveOwnerId;
        static long liveOwnerGeneration=-1L;
        static String livePeer;
        static String foregroundAtActivation;
        // Only one live first-frame ticket under the service monitor.
        static int frameTicket=-1;
        static ResumeIntent snapshot, pendingResume, activeResume;

        static String currentPeer() {
            DanpungProjectionOwner o=current;
            if(o==null)return null;
            synchronized(o) {
                int observed=bits(o.closing,o.has(FINALIZED),o.has(WIRED),o.explicitConnect!=null,
                        o.active!=null,o.has(SEEN),o.handshake!=null,o.sessionOriginUser()>=0);
                switch(WirelessPolicy.decide(26,observed)) {
                case 1: return o.explicitConnect.key();
                case 2: return o.active.key();
                case 3: return o.sessionOriginUser()+":"+o.handshake;
                default: return null;
                }
            }
        }
        static boolean userSelected() {
            DanpungProjectionOwner o=current;
            if(o==null)return false;
            synchronized(o) {
                return WirelessPolicy.decide(27,bits(o.closing,o.has(FINALIZED),o.freshBondSessionLocked()),
                        0,0,0,o.selectedAutoGeneration,o.generation)==1;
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
        private static synchronized int media(int event,int stage,int sample,long gen) {
            if(gen!=cpSessionGen)return 0;
            if(event==OPEN)playback=new int[4];
            int[] ticket=playback;
            if(ticket==null)return 0;
            ticket[2]=sessionFacts;
            int action=(int)WirelessPolicy.evaluate(67,event,stage,sample,ticket,gen,cpSessionGen);
            // A retired Android task cannot regain its session after a lost call.
            if((event==CANCEL||action<0)&&playback==ticket)playback=null;
            return action;
        }
        private static void schedule(AutoCarPlayOps o,Object service,long gen,int stage) {
            int delay=media(DELAY,stage,0,gen);
            if(delay>0)o.postDelayed(new AutoCarPlayTask(stage,service,gen),delay);
        }
        static int firstFrame(ScreenSample sample) {
            return WirelessPolicy.decide(FIRST_FRAME,sample==null?-1:sample.flags,
                    sample==null?0:sample.stream);
        }
        static synchronized boolean playLive(Object svc,long gen) {
            return playback!=null&&(playback[0]&1)==0&&currentSessionLocked(svc,gen);
        }
        static void report(AutoCarPlayOps o,long gen,int event,int stage,int value) {
            String message=WirelessPolicy.line(38,event,(int)(gen>>>32),(int)gen,stage,value);
            if(message!=null)o.log(message);
        }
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
                    o.isMusicPlaying(svc)&&resumeMusic(o,svc),cycle);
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
        private static boolean resumeMusic(AutoCarPlayOps o,Object svc) {
            int main=o.getMainAudio(svc);
            return WirelessPolicy.decide(536,main,main==1?o.vehicleAudioMode(svc):-1)==1;
        }
        static boolean hold(ResumeIntent intent,Object svc,boolean screen) {
            return restore(intent,svc,screen,false);
        }
        static boolean holdInitial(Object svc,boolean screen) {
            ResumeIntent intent;
            synchronized(AutoCarPlay.class) { intent=liveService==svc?activeResume:pendingResume; }
            return restore(intent,svc,screen,true);
        }
        private static boolean restore(ResumeIntent intent,Object svc,boolean screen,boolean initial) {
            try {
                AutoCarPlayOps o=ops;
                boolean strict=!screen&&resumeOnly(), playing=intent!=null&&intent.playing;
                int cycle=intent==null?-1:intent.powerCycle;
                int facts=bits(screen,initial,strict,initial&&(Bridge.sUsb||userSelected()),
                        intent!=null,intent!=null&&intent.matches(currentPeer()),playing,intent!=null&&intent.cpScreen,
                        strict&&propOn(o,PROP_AUTOPLAY),intent!=null&&(screen||strict)&&WirelessPolicy.permitsAuto(1,cycle));
                int plan=WirelessPolicy.decide(535,facts,!screen&&playing?o.vehicleAudioMode(svc):-1,cycle,
                        strict?WirelessPolicy.powerCycle():-1,intent==null?0:android.os.SystemClock.uptimeMillis()-intent.captured,0);
                if(plan!=2)return plan!=1;
                // A remembered TAKE needs a live video probe as well as a matching snapshot.
                int screenFacts=bits(propOn(o,PROP_AUTOENTER),present(o.foregroundActivity(svc)),
                        o instanceof ScreenOps&&((ScreenOps)o).videoSafe(svc,false),isAaProjectionActive());
                return WirelessPolicy.decide(537,screenFacts,blockedBy(o,svc,false))!=1;
            } catch(Throwable unavailable) { return true; }
        }
        // The last getter can dispatch a call, reverse camera, foreground or
        // session change even on the very first launch (no ResumeIntent).
        static boolean entryStillSafe(AutoCarPlayOps o,ResumeIntent intent,Object svc,String initialTop,
                                      boolean wireless,boolean retry,long ownerGen,long gen,int mode) {
            int observed=entryMode(o,svc,wireless,initialTop,retry,ownerGen,gen);
            if(o.isTearingDown())return false;
            boolean video=o instanceof ScreenOps;
            int flags=bits(propOn(o,PROP_AUTOENTER),o.isActivated(svc),video,
                    video&&((ScreenOps)o).videoSafe(svc,false),intent!=null,
                    intent!=null&&present(initialTop)&&initialTop.equals(o.foregroundActivity(svc)),
                    intent!=null&&!isAaProjectionActive(),intent!=null&&!hold(intent,svc,true));
            return WirelessPolicy.decide(531,mode,observed,flags,blockedBy(o,svc,false))==1;
        }
        static void cancelTasksLocked() {
            panelChanged();
            cpSessionGen++;media(CANCEL,0,0,cpSessionGen);
            publishLocked(0);
            foregroundAtActivation=null;
            frameTicket=-1;
        }
        static void onScreenInterrupted() {
            synchronized(AutoCarPlay.class) {
                publishLocked(sessionFacts&~SCREEN);
                frameTicket=-1;
            }
        }

        static void useOps(AutoCarPlayOps custom) {
            stopAppearanceWatch(null);
            synchronized(AutoCarPlay.class) {
                cpSessionGen++;
                sessionFacts=0;
                media(OPEN,0,1,cpSessionGen);
                liveService=null;liveTransport=-1;liveOwnerGeneration=-1L;livePeer=null;
                foregroundAtActivation=null;frameTicket=-1;
                snapshot=null;pendingResume=null;activeResume=null;
                ops=custom==null?DEFAULT_OPS:custom;
            }
        }
        static boolean propOn(AutoCarPlayOps o,String key) {
            return WirelessPolicy.autoOption(o.prop(key))==1;
        }
        static int blockedBy(AutoCarPlayOps o,Object svc,boolean checkSoundSettings) {
            int flags=svc==null||o.isTearingDown()?1:bits(false,o.isPowerOff(svc),o.isScreenOn(svc),
                    o.isRearViewOn(svc),o.getPhoneCall(svc)!=0,o.getCallStatus(svc)!=0,
                    o.isSiri(svc),o.isVuiActive(svc),checkSoundSettings,
                    checkSoundSettings&&o.isSoundSettingsFocused(svc));
            return WirelessPolicy.decide(530,flags);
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
        static boolean initial(Object svc,boolean screen) {
            try {
                AutoCarPlayOps o=ops;
                boolean enabled=propOn(o,screen?PROP_AUTOENTER:PROP_AUTOPLAY);
                if(!enabled||o.isTearingDown())return false;
                boolean hold=holdInitial(svc,screen);
                int guard=screen?blockedBy(o,svc,false):blockedBy(o,svc,true);
                return WirelessPolicy.decide(534,1,guard,hold?1:0)==1;
            } catch(Throwable error) { return false; }
        }
        static boolean allowAutoEnterInit(Object svc) { return initial(svc,true); }
        static boolean allowAutoPlayInit(Object svc) { return initial(svc,false); }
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
                        if(activation<0) { cancelTasksLocked(); return; }
                        sameSession=(activation&REPEATED)!=0;
                        repeatedWireless=(activation&REPEATED_WIRELESS)!=0;
                        if(repeatedWireless) {
                            // W() also reports "already started". A second notification must
                            // not reopen a closed play window or postpone the original entry.
                            if(livePeer==null)livePeer=peer;
                            if(sessionFacts!=0)publishLocked(sessionFacts);
                        } else {
                            if(!sameSession) {
                                frameTicket=WirelessPolicy.decide(763,0,0,0,0,0,0);
                                foregroundAtActivation=foreground;
                            }
                            activeResume=(activation&RESUME)!=0?pendingResume:null;
                            pendingResume=null;snapshot=null;liveService=svc;liveTransport=transport;livePeer=peer;
                            liveOwnerId=ownerId;liveOwnerGeneration=ownerGen;
                            gen=++cpSessionGen;
                            sessionPower=cycle;
                            sessionFacts=0;
                            publishLocked(activation>>>8);
                            if(activeResume!=null)WirelessPolicy.trace(12,gen,2);
                            if(!wantEnter)WirelessPolicy.trace(12,gen,3);
                            if(DIPO_ACTIVITY.equals(foreground))WirelessPolicy.trace(12,gen,10);
                            if(media(OPEN,0,wantPlay?1:0,gen)!=1) { wantEnter=false;wantPlay=false; }
                        }
                    }
                    if(sameSession)clearInitialNightModePreArmed(svc);
                    else armInitialNightModeOnActivated(svc);
                    startAppearanceWatchLocked(svc,policy,override);
                    pendingAppearanceActivation=null;
                }
                if(repeatedWireless)return;
                if(wantEnter)schedule(o,svc,gen,STAGE_ENTER);
                if(wantPlay)schedule(o,svc,gen,STAGE_PLAY);
                report(o,gen,0,transport,bits(wantEnter,wantPlay));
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
                    observe(svc,gen,SCREEN,SCREEN);
                    if(media(CHECK,0,0,gen)!=ALLOW)return;
                }
                AutoCarPlayOps o=ops;
                if(o.isTearingDown())return;
                if(!propOn(o,PROP_AUTOPLAY))return;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen)||media(ARM,0,0,gen)!=ALLOW)return;
                }
                schedule(o,svc,gen,STAGE_PLAY_SCREEN);
                report(o,gen,1,0,0);
            } catch(Throwable error) { }
        }
        // Owner identity and platform calls stay under the same Android guards.
        // Rust decides whether a screen needs an initial launch, a verified
        // background recovery, or cancellation. A retry can never launch cold.
        static int entryMode(AutoCarPlayOps o,Object svc,boolean wireless,String initialTop,
                             boolean retry,long ownerGen,long gen) {
            String top=o.foregroundActivity(svc);
            int screen=o.getScreen(svc);
            int facts=bits(retry,wireless,DIPO_ACTIVITY.equals(top),initialTop!=null&&initialTop.equals(top),
                    present(initialTop),present(top),initialTop!=null&&top!=null,
                    wireless&&isAaProjectionActive()&&!userSelected());
            int next=WirelessPolicy.decide(115,screen,facts,0,0,ownerGeneration(),ownerGen);
            if(next==3)WirelessPolicy.trace(12,gen,10);
            if(next!=1&&next!=2)report(o,gen,4,next,bits(retry,screen<0));
            return next;
        }
        static void waitForFrame(AutoCarPlayOps o,Object svc,long gen,int facts,int frame) {
            int plan;
            synchronized(AutoCarPlay.class) {
                if(!currentSessionLocked(svc,gen))return;
                plan=WirelessPolicy.decide(763,2,frameTicket,facts,frame,ownerGeneration(),liveOwnerGeneration);
                frameTicket=plan<0?-1:plan&255;
            }
            if(plan>=0)o.postDelayed(new AutoCarPlayTask(STAGE_FIRST_FRAME_RETRY,svc,gen),plan>>>8);
        }
        static void runEnter(Object svc,long gen,boolean retry) {
            boolean reserved=false;
            try {
                AutoCarPlayOps o=ops;
                ResumeIntent intent;
                String initialTop;
                long ownerGen;
                int facts;
                boolean wireless;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen))return;
                    wireless=liveTransport==1;
                    facts=bits(retry,wireless);
                    ownerGen=liveOwnerGeneration;
                    if(WirelessPolicy.decide(763,1,frameTicket,facts,0,ownerGeneration(),ownerGen)<0)return;
                    intent=activeResume;
                    initialTop=foregroundAtActivation;
                }
                if(!propOn(o,PROP_AUTOENTER)||o.isTearingDown())return;
                ScreenOps video=o instanceof ScreenOps?(ScreenOps)o:null;
                boolean active=o.isActivated(svc);
                int guard=active?blockedBy(o,svc,false):0;
                boolean sample=active&&guard==0;
                boolean safe=sample&&video!=null&&video.videoSafe(svc,false);
                int flags=bits(true,active,video!=null,safe,
                               sample&&(safe||video==null)&&!hold(intent,svc,true));
                int reason=WirelessPolicy.decide(764,flags,guard,retry?1:0);
                if(reason!=0) {
                    if(reason>0)WirelessPolicy.trace(12,gen,reason);
                    report(o,gen,4,0,0);
                    return;
                }
                int mode=entryMode(o,svc,wireless,initialTop,retry,ownerGen,gen);
                if(mode!=1&&mode!=2)return;
                if(mode==2) {
                    if(video==null)return;
                    ScreenSample first=video.video(ownerGen);
                    int frame=firstFrame(first);
                    if(frame!=FRAME_READY) {
                        waitForFrame(o,svc,gen,facts,frame);
                        reserved=true;
                        return;
                    }
                    if(!video.videoSafe(svc,false)||(retry&&o.getScreen(svc)!=1))return;
                    ScreenSample last=video.video(ownerGen);
                    if(last==null) {
                        waitForFrame(o,svc,gen,facts,FRAME_WAIT);
                        reserved=true;
                        return;
                    }
                    if(WirelessPolicy.decide(533,last.offer==first.offer?1:0,last.stream==first.stream?1:0,
                            firstFrame(last))!=1)return;
                }
                if(!entryStillSafe(o,intent,svc,initialTop,wireless,retry,ownerGen,gen,mode))return;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen)
                        ||WirelessPolicy.decide(763,3,frameTicket,facts,mode,ownerGeneration(),ownerGen)!=1)return;
                    frameTicket=-1;
                }
                if(!autoAllowed(svc,gen))return;
                WirelessPolicy.trace(12,gen,9);
                o.startDipoActivity(svc,0);
                report(o,gen,5,0,0);
            } catch(Throwable error) { }
            finally {
                if(!reserved)synchronized(AutoCarPlay.class) {
                    if(gen==cpSessionGen&&svc==liveService)frameTicket=-1;
                }
            }
        }
        static boolean continuePlay(AutoCarPlayOps o,Object svc,long gen,ResumeIntent intent) {
            if(playLive(svc,gen)&&!o.isTearingDown()) {
                int flags=bits(o.isActivated(svc),propOn(o,PROP_AUTOPLAY),hold(intent,svc,false),
                        playLive(svc,gen),autoAllowed(svc,gen));
                int guard=blockedBy(o,svc,true);
                if(WirelessPolicy.decide(532,flags,guard)==1&&playLive(svc,gen)&&autoAllowed(svc,gen))return true;
            }
            media(DONE,0,0,gen);
            return false;
        }
        static void runPlay(Object svc,long gen,int stage) {
            try {
                AutoCarPlayOps o=ops;
                ResumeIntent intent;
                int action;
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen))return;
                    action=media(CHECK,stage,0,gen);
                    intent=activeResume;
                }
                if(action==OBSERVE) {
                    if(!o.isTearingDown()&&o.isActivated(svc))
                        observe(svc,gen,PLAYING,o.isMusicPlaying(svc)?PLAYING:0);
                    return;
                }
                if(action!=ALLOW)return;
                boolean enabled=propOn(o,PROP_AUTOPLAY), stopped=enabled&&o.isTearingDown();
                boolean active=enabled&&!stopped&&o.isActivated(svc), safe=active&&safeGuards(o,svc,true);
                int sample=bits(enabled,stopped,active,safe,safe&&hold(intent,svc,false));
                synchronized(AutoCarPlay.class) {
                    if(!currentSessionLocked(svc,gen))return;
                    action=media(CONSUME,stage,sample,gen);
                }
                boolean tookMain=false;
                while(action>0) {
                    int value=0;
                    switch(action) {
                    case DEFER: case CLOSE: case TEARDOWN: case ALREADY:
                        report(o,gen,action,stage,0);return;
                    case HELD:
                        boolean resume=intent!=null&&intent.playing;
                        report(o,gen,action,bits(intent!=null,resume),resume?o.vehicleAudioMode(svc):-1);
                        return;
                    case SAMPLE:
                    case CONFIRM:
                        boolean playing=o.isMusicPlaying(svc);
                        observe(svc,gen,PLAYING,playing?PLAYING:0);
                        value=action==CONFIRM?(playing?1:0):playing?o.getMainAudio(svc):-1;
                        break;
                    case FOCUS:
                        if(!continuePlay(o,svc,gen,intent))return;
                        boolean focused=o.acquireAudioFocusAndMicom(svc);
                        observe(svc,gen,AUDIO_FOCUS,focused?AUDIO_FOCUS:0);
                        if(!continuePlay(o,svc,gen,intent))return;
                        if(!focused)report(o,gen,action,stage,0);
                        value=focused?1:0;
                        break;
                    case MAIN: value=o.getMainAudio(svc);break;
                    case REQUEST_MAIN:
                        if(!continuePlay(o,svc,gen,intent))return;
                        o.requestMainAudio(svc);
                        tookMain=true;
                        if(!continuePlay(o,svc,gen,intent))return;
                        break;
                    case PLAY:
                        if(!continuePlay(o,svc,gen,intent))return;
                        o.playExplicit(svc);
                        observe(svc,gen,REQUESTED,REQUESTED);
                        report(o,gen,action,stage,tookMain?1:0);
                        break;
                    case FINISH:
                        int delay=media(FINISH,stage,o.isTearingDown()?1:0,gen);
                        if(delay>0&&playLive(svc,gen))o.postDelayed(new AutoCarPlayTask(STAGE_PLAY_RETRY,svc,gen),delay);
                        return;
                    default: return;
                    }
                    synchronized(AutoCarPlay.class) {
                        if(!currentSessionLocked(svc,gen))return;
                        action=media(action,stage,value,gen);
                    }
                }
            } catch(Throwable error) { media(DONE,0,0,gen); }
        }
    }
}
