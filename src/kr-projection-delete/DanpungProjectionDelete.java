package com.android.settings2.bluetooth;

import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.dipo.DiPOManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.ServiceManager;
import android.phoneprojection.IPPManager;
import android.phoneprojection.IWLDeviceListener;
import android.phoneprojection.WLDeviceInfo;
import android.util.Log;
import com.hkmc.Feature;
import com.hkmc.userprofile.UserProfileManager;
import java.util.HashMap;
import java.util.Locale;

public final class DanpungProjectionDelete extends IWLDeviceListener.Stub {
    static final String TAG="DanpungPPDelete";
     
    static final long AA_END_TIMEOUT_MS=10000L;
    static final long CP_END_TIMEOUT_MS=15000L;
    static final long RECOVER_DELAY_MS=250L;
    static final long RECOVER_MAX_TRIES=8L;
     
    static final String AA_GATE_KEY="persist.danpung.delete.aa";
    static volatile int gateLogged=-1;
    static volatile DanpungProjectionDelete instance;
    static boolean initializing;
    static final int BIND_NONE=0;
    static final int BIND_IN_FLIGHT=1;
    static final int BIND_CONFIRMED=2;
    static final int BIND_UNKNOWN=3;
    static final long BIND_WAIT_MS=2000L;
    final Context context;
    final Handler worker;
    final UserProfileManager profile;
    final HashMap<String,Pending> pending=new HashMap<String,Pending>();
    volatile IPPManager manager;
    IBinder boundBinder;
    long bindGen;
    int bindState;
    Thread inFlightThread;
    BinderDeath deathRecipient;
    boolean attempted,registered;
    long sequence;

    static final class BinderDeath implements IBinder.DeathRecipient {
        final DanpungProjectionDelete owner;
        final IBinder binder;
        final long gen;
        BinderDeath(DanpungProjectionDelete owner,IBinder binder,long gen) {
            this.owner=owner;this.binder=binder;this.gen=gen;
        }
        @Override public void binderDied() { owner.onBinderDied(binder,gen); }
    }

    static final class Pending {
        final String address,serial,mac;
        final int user,type;
        final long id;
        boolean ended,cancelled,queued,disconnectInitiated;
        Pending(WLDeviceInfo info,long id) {
            address=normal(info.getWLDevBtAddr());serial=info.getWLDevSerialNum();
            mac=info.getWLDevMacAddr();user=info.getWLDevUserType();type=info.getWLDType();this.id=id;
        }
        String key() { return user+":"+address; }
    }
    DanpungProjectionDelete(Context ctx) {
        Context app=ctx.getApplicationContext();context=app==null?ctx:app;
        profile=Feature.hasFeature("com.hkmc.software.user.profile")?new UserProfileManager(context):null;
        HandlerThread thread=new HandlerThread("DanpungPPDelete");thread.start();
        worker=new Handler(thread.getLooper());
    }
    static String normal(String s) { return s==null?"":s.toUpperCase(Locale.US); }
    static boolean present(String s) { return s!=null&&s.length()!=0; }
    static boolean same(String a,String b) { return normal(a).equals(normal(b)); }
     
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
    static void log(String s) { if(logOn())Log.i(TAG,s); }
     
    static boolean aaEnabled() {
        boolean on;
        try {
            Object value=Class.forName("android.os.SystemProperties").getMethod("get",String.class).invoke(null,AA_GATE_KEY);
            on="1".equals(value);
        } catch(Throwable error) { on=false; }
        int state=on?1:0;
        if(gateLogged!=state) { gateLogged=state;log(on?"AA deferred delete gate on":"AA deferred delete gate off"); }
        return on;
    }

    static void clearStalePending(String address) {
        DanpungProjectionDelete value=instance;
        if(value==null||!present(address))return;
        try {
            int user=value.user();
            String key=user+":"+normal(address);
            synchronized(value) {
                Pending existing=value.pending.get(key);
                if(existing!=null) {
                    existing.cancelled=true;
                    value.pending.remove(key);
                }
            }
        } catch(Throwable ignored) { }
    }

    public static boolean maybeDelete(Context context,aW owner,String address) {
        if(context==null||owner==null||!BluetoothAdapter.checkBluetoothAddress(address))return false;
        boolean held=false;
        try {
            DiPOManager dipo=(DiPOManager)context.getSystemService("dipo");
            boolean cp=dipo!=null&&dipo.isDiPOActivated();
            if(!cp&&!aaEnabled()) { clearStalePending(address);return false; }
            IBinder binder=ServiceManager.getService("phoneprojection");
            IPPManager manager=IPPManager.Stub.asInterface(binder);
            if(manager==null) {
                if(!cp) { clearStalePending(address);return false; }
                // Without the PP Binder no active CP/AA address can be read, so
                // the deleted phone cannot be told apart from the active CP phone.
                
                // phone (this is why same-type case CP-12 stays design-dependent).
                log("delete held: owner service unavailable");return true;
            }
            int type;
            if(cp) {
                if(!same(address,manager.getCPConnectedBTAddress())) { clearStalePending(address);return false; }
                // Confirmed only after both checks: a throw in either one is a
                // failure before confirmation and takes the stock delete (F8).
                if(manager.getWLDeviceTransferType(address,null)!=1) { clearStalePending(address);return false; }
                type=1;held=true;
            } else {
                
                if(manager.getWLDeviceTransferType(address,null)!=1) { clearStalePending(address);return false; }
                String aa=manager.getAAConnectedBTAddress();
                if(!present(aa)||!same(address,aa)) { clearStalePending(address);return false; }
                type=2;
            }
            DanpungProjectionDelete value=instance;
            if(value==null) {
                boolean create=false;
                synchronized(DanpungProjectionDelete.class) {
                    value=instance;
                    if(value==null&&!initializing) { initializing=true;create=true; }
                }
                if(create) {
                    try { value=new DanpungProjectionDelete(context);instance=value; }
                    finally { synchronized(DanpungProjectionDelete.class) { initializing=false; } }
                }
                if(value==null) { log(held?"delete held: observer initialization pending":"delete stock: observer initialization pending");return held; }
            }
            int user=value.user();
            WLDeviceInfo info=manager.getWLDeviceInfo(address,null,user);
            if(!value.match(info,address,user,type)) {
                if(!held)clearStalePending(address);
                log(held?"delete held: current CP record unavailable":"delete stock: current AA record unavailable");return held;
            }
            Pending request;boolean created=false;
            synchronized(value) {
                String key=user+":"+normal(address);
                request=value.pending.get(key);
                if(request==null||request.cancelled||request.ended||request.type!=type) {
                    if(request!=null)request.cancelled=true;
                    request=new Pending(info,++value.sequence);value.pending.put(key,request);created=true;
                }
            }
            try {
                if(!value.register(binder,manager)) {
                    value.forget(request);log(held?"delete held: listener unavailable":"delete stock: listener unavailable");return held;
                }
            } catch(Exception error) {
                value.forget(request);log(held?"delete held: listener registration failed":"delete stock: listener registration failed");return held;
            }
            // One Timeout per Pending: AA falls back to stock delete after 10s; CP fails closed after 15s.
            if(created) {
                long delayMs=type==2?AA_END_TIMEOUT_MS:CP_END_TIMEOUT_MS;
                if(!value.worker.postDelayed(new Timeout(value,request),delayMs)) {
                    value.forget(request);log(held?"delete held: CP timeout worker rejected":"delete stock: AA timeout worker rejected");return held;
                }
            }
            // Listening and pending identity exist before a fast native end.
            // An explicit repeated delete retries a failed/no-op disconnect;
            // it reuses the one Pending and does not add another listener.
            try { owner.ch(); }
            catch(Exception error) {
                value.forget(request);log(held?"delete held: disconnect request failed":"delete stock: disconnect request failed");return held;
            }
            synchronized(value) { request.disconnectInitiated=true; }
            log(type==1?"active wireless CP deletion waits for matching end":"active wireless AA deletion waits for matching end");
            return true;
        } catch(Exception error) {
            if(!held)clearStalePending(address);
            log(held?"delete coordination unavailable; held":"delete coordination unavailable; stock delete");
            return held;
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
    static IBinder resolveBinder(IPPManager value) {
        IBinder raw=null;
        if(value!=null) {
            try { raw=value.asBinder(); } catch(Throwable ignored) { }
        }
        if(raw==null) {
            try { raw=ServiceManager.getService("phoneprojection"); } catch(Throwable ignored) { }
        }
        return raw;
    }
    void onBinderDied(IBinder deadBinder,long gen) {
        boolean empty=true;
        synchronized(this) {
            if(boundBinder!=deadBinder||bindGen!=gen)return;
            boundBinder=null;manager=null;deathRecipient=null;
            bindState=BIND_NONE;attempted=false;registered=false;inFlightThread=null;
            empty=pending.isEmpty();
            notifyAll();
        }
        if(!empty)worker.post(new Recover(this,1L));
    }
    void recover(long attempt) {
        java.util.ArrayList<Pending> snapshot;
        synchronized(this) {
            if(pending.isEmpty())return;
            snapshot=new java.util.ArrayList<Pending>(pending.values());
        }
        IBinder fresh=null;
        IPPManager mgr=null;
        try {
            fresh=ServiceManager.getService("phoneprojection");
            if(fresh!=null&&binderAlive(fresh))mgr=IPPManager.Stub.asInterface(fresh);
        } catch(Throwable ignored) { }
        boolean bound=false;
        if(fresh!=null&&mgr!=null) {
            try { bound=register(fresh,mgr); } catch(Exception ignored) { bound=false; }
        }
        if(!bound) {
            if(attempt<RECOVER_MAX_TRIES)worker.postDelayed(new Recover(this,attempt+1L),RECOVER_DELAY_MS);
            return;
        }
        for(int i=0;i<snapshot.size();i++) {
            Pending p=snapshot.get(i);
            boolean activePending=false;
            synchronized(this) {
                if(pending.get(p.key())==p&&!p.cancelled&&!p.queued&&p.disconnectInitiated)activePending=true;
            }
            if(!activePending)continue;
            int state=-1;
            try { state=busy(p); } catch(Exception ignored) { state=-1; }
            if(state==0) {
                boolean runNow=false;
                synchronized(this) {
                    if(pending.get(p.key())==p&&!p.cancelled&&!p.queued&&p.disconnectInitiated) {
                        p.ended=true;p.queued=true;runNow=true;
                    }
                }
                if(runNow) {
                    if(!worker.post(new Finish(this,p)))forget(p);
                }
            }
        }
    }
    boolean register(IPPManager value) throws Exception {
        return register(resolveBinder(value),value);
    }
    boolean register(IBinder raw,IPPManager value) throws Exception {
        if(value==null)return false;
        if(raw!=null&&!binderAlive(raw)) {
            synchronized(this) {
                if(boundBinder==raw) {
                    boundBinder=null;manager=null;deathRecipient=null;
                    bindState=BIND_NONE;attempted=false;registered=false;inFlightThread=null;
                    notifyAll();
                }
            }
            return false;
        }
        long gen;IBinder oldBinder=null;BinderDeath oldDeath=null;BinderDeath newDeath=null;
        long waits=0L;
        synchronized(this) {
            while(true) {
                boolean activeSlot=manager!=null&&(attempted||registered||bindState==BIND_IN_FLIGHT);
                boolean sameTarget=activeSlot&&(raw!=null?(boundBinder==raw):(boundBinder==null&&manager==value));
                if(sameTarget) {
                    if(bindState==BIND_CONFIRMED) {
                        manager=value;
                        return true;
                    }
                    if(bindState==BIND_UNKNOWN)return false;
                    if(bindState==BIND_IN_FLIGHT) {
                        if(inFlightThread==Thread.currentThread())return false;
                        if(waits>=10L)return false;
                        long startGen=bindGen;
                        waits+=1L;
                        try { wait(200L); } catch(InterruptedException interrupted) { Thread.currentThread().interrupt();return false; }
                        if(bindGen!=startGen||(raw!=null&&boundBinder!=raw)) {
                            IBinder latest=null;
                            try { latest=ServiceManager.getService("phoneprojection"); } catch(Throwable ignored) { }
                            if(latest!=null&&binderAlive(latest)) {
                                if(boundBinder==latest&&bindState==BIND_CONFIRMED)return true;
                                IPPManager freshMgr=null;
                                try { freshMgr=IPPManager.Stub.asInterface(latest); } catch(Throwable ignored) { }
                                if(freshMgr!=null) {
                                    raw=latest;value=freshMgr;
                                    continue;
                                }
                            }
                            return false;
                        }
                        if(raw!=null&&!binderAlive(raw))return false;
                        continue;
                    }
                }
                if(raw!=null&&boundBinder!=null&&boundBinder!=raw&&binderAlive(boundBinder)) {
                    IBinder latest=null;
                    try { latest=ServiceManager.getService("phoneprojection"); } catch(Throwable ignored) { }
                    if(latest!=null&&latest==boundBinder&&latest!=raw) {
                        if(bindState==BIND_CONFIRMED)return true;
                        IPPManager freshMgr=null;
                        try { freshMgr=IPPManager.Stub.asInterface(latest); } catch(Throwable ignored) { }
                        if(freshMgr!=null&&waits<10L) {
                            raw=latest;value=freshMgr;
                            continue;
                        }
                        return false;
                    }
                }
                oldBinder=boundBinder;oldDeath=deathRecipient;
                gen=++bindGen;
                boundBinder=raw;manager=value;
                newDeath=raw!=null?new BinderDeath(this,raw,gen):null;
                deathRecipient=newDeath;
                bindState=BIND_IN_FLIGHT;attempted=true;registered=false;
                inFlightThread=Thread.currentThread();
                break;
            }
        }
        if(oldBinder!=null&&oldBinder!=raw&&oldDeath!=null)unlinkDeath(oldBinder,oldDeath);
        if(raw!=null&&!linkDeath(raw,newDeath)) {
            synchronized(this) {
                if(bindGen==gen&&boundBinder==raw&&bindState==BIND_IN_FLIGHT) {
                    boundBinder=null;manager=null;deathRecipient=null;
                    bindState=BIND_NONE;attempted=false;registered=false;inFlightThread=null;
                    notifyAll();
                }
            }
            return false;
        }
        try {
            value.addWLDeviceInfoListener(this);
        } catch(Exception error) {
            boolean stillAlive=true;
            if(raw!=null&&!binderAlive(raw))stillAlive=false;
            synchronized(this) {
                if(bindGen==gen&&(raw!=null?boundBinder==raw:manager==value)&&bindState==BIND_IN_FLIGHT) {
                    inFlightThread=null;
                    if(stillAlive) {
                        bindState=BIND_UNKNOWN;registered=false;
                    } else {
                        boundBinder=null;manager=null;deathRecipient=null;
                        bindState=BIND_NONE;attempted=false;registered=false;
                    }
                    notifyAll();
                }
            }
            throw error;
        }
        synchronized(this) {
            if(bindGen==gen&&(raw!=null?boundBinder==raw:manager==value)&&bindState==BIND_IN_FLIGHT) {
                bindState=BIND_CONFIRMED;registered=true;inFlightThread=null;
                notifyAll();
                return true;
            }
            if(inFlightThread==Thread.currentThread()) { inFlightThread=null;notifyAll(); }
            return false;
        }
    }
    IPPManager liveManager() {
        IPPManager cur;IBinder b;
        synchronized(this) { cur=manager;b=boundBinder; }
        if(cur!=null&&(b==null||binderAlive(b)))return cur;
        try {
            IBinder fresh=ServiceManager.getService("phoneprojection");
            if(fresh!=null&&binderAlive(fresh)) {
                IPPManager m=IPPManager.Stub.asInterface(fresh);
                if(m!=null)return m;
            }
        } catch(Throwable ignored) { }
        return b!=null?null:cur;
    }
    int user() { return profile==null?0:profile.getUserType(); }
    boolean match(WLDeviceInfo info,String address,int user,int type) {
        return info!=null&&info.getWLDType()==type&&info.getWLTransferType()==1
            &&info.getWLDevUserType()==user&&same(info.getWLDevBtAddr(),address);
    }
    boolean match(WLDeviceInfo info,Pending p) {
        return match(info,p.address,p.user,p.type)&&same(info.getWLDevSerialNum(),p.serial)
            &&same(info.getWLDevMacAddr(),p.mac);
    }
    boolean eventMatch(WLDeviceInfo info,Pending p) {
        // An older registered row may have no serial. The adapter's end
        // event carries the fresh native ID; exact BT/profile/type still bind
        // it to this pending deletion. Conflicting nonempty serials are refused.
        return match(info,p.address,p.user,p.type)&&(!present(p.serial)
            ||!present(info.getWLDevSerialNum())||same(info.getWLDevSerialNum(),p.serial));
    }
    boolean valid(Pending p) {
        synchronized(this) { return pending.get(p.key())==p&&!p.cancelled&&p.ended; }
    }
    void forget(Pending p) {
        synchronized(this) {
            p.cancelled=true;
            if(pending.get(p.key())==p)pending.remove(p.key());
        }
    }
     
    int busy(Pending p) throws Exception {
        IPPManager mgr=liveManager();
        if(mgr==null)return -1;
        if(p.type==2)return same(p.address,mgr.getAAConnectedBTAddress())?1:0;
        DiPOManager dipo=(DiPOManager)context.getSystemService("dipo");
        if(dipo==null)return -1;
        if(!dipo.isDiPOActivated())return 0;
        String active=mgr.getCPConnectedBTAddress();
        if(!present(active))return -1;
        return same(active,p.address)?1:0;
    }
     
    void finish(Pending p) {
        boolean keep=false,aa=p.type==2;
        try {
            if(!valid(p))return;
            IPPManager mgr=liveManager();
            if(mgr==null) {
                keep=aa;log(aa?"deferred AA deletion unavailable; stock fallback pending":"deferred deletion unavailable; no forced deletion");return;
            }
            // Authentic PPService executes this read-only query under the same
            // mWLDeviceListeners monitor as the entire status fanout. Returning
            // on this separate worker therefore orders us after all listeners,
            // including the owner if it was registered later than this helper.
            // Its return value is not a connectivity predicate and is ignored.
            mgr.isCPAutoConnectionAvailableDevice("");
            if(!valid(p)) { log("deferred delete dropped: peer reconnected");return; }
            if(user()!=p.user) {
                keep=aa;log(aa?"deferred AA delete: profile changed; stock fallback pending":"deferred CP delete dropped: profile changed");return;
            }
            int busy=busy(p);
            if(busy>0) {
                keep=aa;log(aa?"deferred AA delete: peer still marked active; stock fallback pending":"deferred CP delete dropped: same peer active again");return;
            }
            if(busy<0) { log("deferred CP delete dropped: active CP peer unknown");return; }
            WLDeviceInfo record=mgr.getWLDeviceInfo(p.address,p.serial,p.user);
            if(record==null) { log("delete already completed");return; }
            if(!match(record,p)) {
                keep=aa;log(aa?"deferred AA delete: record changed; stock fallback pending":"deferred CP delete dropped: record changed");return;
            }
            if(!valid(p)) { log("deferred delete dropped: peer reconnected before deletion");return; }
            if(user()!=p.user||busy(p)!=0) {
                keep=aa;log(aa?"deferred AA delete: state changed before deletion; stock fallback pending":"deferred CP delete dropped: state changed before deletion");return;
            }
            boolean result=mgr.onWLDeviceDeleteDB(p.address,p.serial,p.user);
            log(p.type==1?(result?"deferred CP database deletion completed":"deferred CP deletion not confirmed"):(result?"deferred AA database deletion completed":"deferred AA deletion not confirmed"));
        } catch(Exception error) {
            keep=aa;log(aa?"deferred AA deletion unavailable; stock fallback pending":"deferred deletion unavailable; no forced deletion");
        }
        finally { if(!keep)forget(p); }
    }
    /** AA falls back to stock aW.l deletion after 10s; CP fails closed after 15s with no forced delete. */
    void timeout(Pending p) {
        synchronized(this) {
            // Not gated on ended: a kept AA request (see finish) ends here. The
            // worker is one thread, so this never overlaps a Finish.
            if(pending.get(p.key())!=p||p.cancelled)return;
            p.cancelled=true;pending.remove(p.key());
        }
        if(p.type!=2) {
            log("CP end not seen in time; pending deletion cleared without forced delete");
            return;
        }
        try {
            IPPManager mgr=liveManager();
            if(mgr==null) { log("AA end not seen in time; stock deletion unavailable");return; }
            boolean result=mgr.onWLDeviceDeleteDB(p.address,null,p.user);
            log(result?"AA end not seen in time; stock deletion completed":"AA end not seen in time; stock deletion not confirmed");
        } catch(Exception error) { log("AA end not seen in time; stock deletion unavailable"); }
    }
    static final class Finish implements Runnable {
        final DanpungProjectionDelete owner;final Pending pending;
        Finish(DanpungProjectionDelete owner,Pending pending) { this.owner=owner;this.pending=pending; }
        public void run() { owner.finish(pending); }
    }
    static final class Timeout implements Runnable {
        final DanpungProjectionDelete owner;final Pending pending;
        Timeout(DanpungProjectionDelete owner,Pending pending) { this.owner=owner;this.pending=pending; }
        public void run() { owner.timeout(pending); }
    }
    static final class Recover implements Runnable {
        final DanpungProjectionDelete owner;final long attempt;
        Recover(DanpungProjectionDelete owner,long attempt) { this.owner=owner;this.attempt=attempt; }
        public void run() { owner.recover(attempt); }
    }
    @Override public void requestWLDeviceConnectStatusUpdate(WLDeviceInfo info,int state) {
        if(info==null||info.getWLTransferType()!=1)return;
        int type=info.getWLDType();
        if(type!=1&&type!=2)return;
        Pending request=null;
        synchronized(this) {
            String key=info.getWLDevUserType()+":"+normal(info.getWLDevBtAddr());
            Pending p=pending.get(key);
            if(p==null||p.type!=type||!eventMatch(info,p)||p.cancelled)return;
            if(state==2||state==3) {
                if(p.ended||p.disconnectInitiated) { p.cancelled=true;pending.remove(key); }
                return;
            }
            if(state!=4||p.queued)return;
            p.ended=true;p.queued=true;request=p;
        }
        if(!worker.post(new Finish(this,request))) {
            forget(request);log("delete worker rejected operation");
        }
    }
    @Override public boolean isCPAutoConnectionAvailableDevice(String address) { return false; }
    @Override public void onCarPlaySupportOOB(boolean enabled) { }
    @Override public void requestConnectSPP(String address) { }
    @Override public void requestDisconnectSPP(String address) { }
    @Override public void requestWLDeviceDisconnectedByUser(WLDeviceInfo info) { }
    @Override public void requestWLDeviceInfoAdd(WLDeviceInfo info) { }
    @Override public void requestWLDeviceInfoUpdate(WLDeviceInfo info) { }
    @Override public void requestWLDeviceReadyStatusUpdate(WLDeviceInfo info,int ready) { }
}
