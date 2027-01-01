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
     
    private static native int nativeDelete(int op,int a,int b,int c,int d,long x,long y);
    private static volatile boolean verified;

    private static synchronized boolean loadPolicy() {
        if(verified)return true;
        try {
            if("Dalvik".equals(System.getProperty("java.vm.name")))
                System.load("/system/lib/libDWireless.so");
            else System.loadLibrary("DWireless");
            verified=nativeDelete(0,ADMISSION[0],ADMISSION[1],ADMISSION[2],ADMISSION[3],ADMISSION[4],0)==1;
        } catch(LinkageError unavailable) { return false; }
        catch(SecurityException denied) { return false; }
        return verified;
    }
    private static int policy(int op,int a,int b,int c,int d) {
        return (verified||loadPolicy()) ? nativeDelete(op,a,b,c,d,0,0) : -1;
    }

    static final String AA_GATE_KEY="persist.danpung.delete.aa";
    static volatile int gateLogged=-1;
    static volatile DanpungProjectionDelete instance;
    static boolean initializing;
    static final int BIND_NONE=0;
    static final int BIND_IN_FLIGHT=1;
    static final int BIND_CONFIRMED=2;
    static final int BIND_UNKNOWN=3;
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
        final String key;
        int state;
        Pending(WLDeviceInfo info) {
            address=normal(info.getWLDevBtAddr());serial=info.getWLDevSerialNum();
            mac=info.getWLDevMacAddr();user=info.getWLDevUserType();type=info.getWLDType();
            key=user+":"+address;
        }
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
            String key=value.user()+":"+normal(address);
            synchronized(value) { value.pending.remove(key); }
        } catch(Throwable ignored) { }
    }

    public static boolean maybeDelete(Context context,aW owner,String address) {
        if(context==null||owner==null||!BluetoothAdapter.checkBluetoothAddress(address))return false;
        if(!loadPolicy())return true;
        boolean held=false;
        try {
            DiPOManager dipo=(DiPOManager)context.getSystemService("dipo");
            boolean cp=dipo!=null&&dipo.isDiPOActivated();
            held=cp; // A service failure during CP identification cannot authorize stock deletion.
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
            // Keep the OEM query order: CP resolves the current address first.
            int transfer;
            boolean samePhone;
            if(cp) {
                samePhone=same(address,manager.getCPConnectedBTAddress());
                transfer=samePhone?manager.getWLDeviceTransferType(address,null):-1;
            } else {
                transfer=manager.getWLDeviceTransferType(address,null);
                samePhone=transfer==1&&same(address,manager.getAAConnectedBTAddress());
            }
            int type=policy(10,cp?1:0,samePhone?1:0,transfer,0);
            if(type<=0) { clearStalePending(address);return false; }
            held=type==1;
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
                if(request==null||policy(9,request.state,
                        request.type,type,value.match(info,request)?1:0)!=1) {
                    request=new Pending(info);value.pending.put(key,request);created=true;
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
                int delayMs=policy(2,type,0,0,0);
                if(delayMs<=0||!value.worker.postDelayed(new Timeout(value,request),delayMs)) {
                    value.forget(request);log(held?"delete held: CP timeout worker rejected":"delete stock: AA timeout worker rejected");return held;
                }
            }
            // Listening and pending identity exist before a fast native end.
            // An explicit repeated delete retries a failed/no-op disconnect;
            // it reuses the one Pending and does not add another listener.
            if(!value.claim(request,manager,REQUEST)) { value.forget(request);return true; }
            try { owner.ch(); }
            catch(Exception error) {
                value.forget(request);log(held?"delete held: disconnect request failed":"delete stock: disconnect request failed");return held;
            }
            if(!value.advance(request,RETURNED,0))return true;
            value.scheduleEnd(request);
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
            clearBoundLocked();
            empty=pending.isEmpty();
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
            int delay=nativeDelete(3,0,0,0,0,attempt,0);
            if(delay>0)worker.postDelayed(new Recover(this,attempt+1L),delay);
            return;
        }
        for(int i=0;i<snapshot.size();i++) {
            Pending p=snapshot.get(i);
            if(!advance(p,RECOVER,0))continue;
            int state=-1;
            try { state=busy(p); } catch(Exception ignored) { state=-1; }
            if(state==0 && advance(p,RECOVERED,0))scheduleEnd(p);
        }
    }
    private void clearBoundLocked() {
        boundBinder=null;manager=null;deathRecipient=null;inFlightThread=null;
        bindState=BIND_NONE;attempted=false;registered=false;
        notifyAll();
    }

    private synchronized boolean completeBind(IBinder raw,IPPManager value,long gen,boolean success) {
        boolean alive=raw==null||binderAlive(raw);
        boolean owns=(raw!=null?boundBinder==raw:manager==value)&&bindState==BIND_IN_FLIGHT;
        int result=nativeDelete(5,owns?1:0,success?1:0,alive?1:0,0,gen,bindGen);
        if(result<0)return false;
        if(result==BIND_NONE) { clearBoundLocked();return false; }
        inFlightThread=null;bindState=result;registered=result==BIND_CONFIRMED;
        notifyAll();
        return registered;
    }

    boolean register(IPPManager value) throws Exception {
        return register(resolveBinder(value),value);
    }
    boolean register(IBinder raw,IPPManager value) throws Exception {
        if(value==null||!loadPolicy())return false;
        if(raw!=null&&!binderAlive(raw)) {
            synchronized(this) { if(boundBinder==raw)clearBoundLocked(); }
            return false;
        }
        long gen;IBinder oldBinder=null;BinderDeath oldDeath=null;BinderDeath newDeath=null;
        long waits=0L;
        synchronized(this) {
            while(true) {
                boolean sameTarget=raw!=null?boundBinder==raw:boundBinder==null&&manager==value;
                int flags=(manager!=null?1:0)|(attempted?2:0)|(registered?4:0)|(sameTarget?8:0)
                        |(inFlightThread==Thread.currentThread()?16:0)
                        |(raw!=null&&boundBinder!=null&&boundBinder!=raw?32:0);
                int next=nativeDelete(4,bindState,flags,0,0,waits,0);
                if(next<=0)return false;
                if(next==2) { manager=value;return true; }
                boolean wake=next>3;
                if(wake) {
                    long startGen=bindGen;
                    waits+=1L;
                    try { wait(next); } catch(InterruptedException interrupted) { Thread.currentThread().interrupt();return false; }
                    if(bindGen==startGen&&(raw==null||boundBinder==raw)) {
                        if(raw!=null&&!binderAlive(raw))return false;
                        continue;
                    }
                }
                if(wake||binderAlive(boundBinder)) {
                    IBinder latest=null;
                    try { latest=ServiceManager.getService("phoneprojection"); } catch(Throwable ignored) { }
                    int observed=binderAlive(latest)?(latest==boundBinder?1:2):0;
                    int refresh=nativeDelete(14,wake?1:0,observed,bindState,0,waits,0);
                    if(refresh<=0)return false;
                    if(refresh==2)return true;
                    if(refresh==3) {
                        value=IPPManager.Stub.asInterface(latest);
                        if(value==null)return false;
                        raw=latest;
                        continue;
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
                    clearBoundLocked();
                }
            }
            return false;
        }
        try {
            value.addWLDeviceInfoListener(this);
        } catch(Exception error) {
            completeBind(raw,value,gen,false);
            throw error;
        }
        return completeBind(raw,value,gen,true);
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
        if(info==null)return false;
        int identity=(info.getWLDevUserType()==user?1:0)|(same(info.getWLDevBtAddr(),address)?2:0);
        return policy(6,type,info.getWLDType(),info.getWLTransferType(),identity)==1;
    }
    private boolean checkedRecord(WLDeviceInfo info,Pending p,boolean event) {
        if(!match(info,p.address,p.user,p.type))return false;
        String serial=info.getWLDevSerialNum();
        int flags=1|(present(p.serial)?2:0)|(present(serial)?4:0)|(same(serial,p.serial)?8:0)
                |(!event&&same(info.getWLDevMacAddr(),p.mac)?16:0);
        return policy(7,flags,event?1:0,0,0)==1;
    }
    boolean match(WLDeviceInfo info,Pending p) { return checkedRecord(info,p,false); }
    boolean eventMatch(WLDeviceInfo info,Pending p) { return checkedRecord(info,p,true); }

    // Compile-time IDs used only by the native ABI handshake.
    private static final int[] ADMISSION = {0x6361, 0x1f05, 0x1f0d, 0x7f7d, 0xe7e5};
    private static final int REQUEST=0, RECOVER=1, ENQUEUE=2, COMPLETE=3, AA_TIMEOUT=4;
    private static final int RETURNED=5, RECOVERED=6, STATUS=7;
    // Compare and update under the same lock. A dropped/replaced reference
    // cannot finish, even if the callback for a different ticket is delayed.
    private synchronized boolean advance(Pending p,int event,int facts) {
        if(pending.get(p.key)!=p)return false;
        int next=policy(16,p.state,event,facts,p.type);
        if(next<0)return false;
        if(next==0)pending.remove(p.key);
        else p.state=next;
        return true;
    }

    private boolean claim(Pending p,IPPManager expected,int action) {
        IBinder observed;long gen;
        synchronized(this) { observed=boundBinder;gen=bindGen; }
        boolean live=binderAlive(observed);
        int profileNow=user();
        IBinder service=ServiceManager.getService("phoneprojection");
        synchronized(this) {
            int identity=(live?1:0)|(service==observed?2:0)|(manager==expected?4:0)
                    |(registered?8:0)|(observed==boundBinder?16:0);
            return advance(p,action,nativeDelete(11,identity,bindState,profileNow>=0?1:0,
                    profileNow==p.user?1:0,gen,bindGen));
        }
    }
    private void scheduleEnd(Pending p) {
        if(!advance(p,ENQUEUE,0))return;
        if(!worker.post(new Finish(this,p))) {
            forget(p);log("delete worker rejected operation");
        }
    }
    synchronized void forget(Pending p) {
        if(pending.get(p.key)==p)pending.remove(p.key);
    }

    int busy(Pending p) throws Exception {
        IPPManager mgr=liveManager();
        if(mgr==null)return -1;
        int active=1;
        String address=null;
        if(p.type==2)address=mgr.getAAConnectedBTAddress();
        else {
            DiPOManager dipo=(DiPOManager)context.getSystemService("dipo");
            active=dipo==null?-1:dipo.isDiPOActivated()?1:0;
            if(active==1)address=mgr.getCPConnectedBTAddress();
        }
        return policy(12,p.type,active,present(address)?1:0,same(address,p.address)?1:0);
    }
     
    private static final int BARRIER=1, CHECK_LINK=2, READ_ROW=3, RECHECK=4, CLAIM=5;
    private static final int WAIT_AA=6, FAILED=7, TIMEOUT=8;
    private synchronized int next(Pending p,int stage,int result) {
        return policy(13,pending.get(p.key)==p?p.state:-1,p.type,stage,result);
    }
    private void complete(Pending p,int mode) {
        int step=next(p,mode,0);
        try {
            if(step<=0)return;
            IPPManager mgr=liveManager();
            if(mgr==null) { step=next(p,mode|FAILED,-1);return; }
            while(step>0&&step<CLAIM) {
                int value;
                if(step==BARRIER) {
                    mgr.isCPAutoConnectionAvailableDevice("");
                    value=0;
                } else if(step==READ_ROW) {
                    WLDeviceInfo row=mgr.getWLDeviceInfo(p.address,p.serial,p.user);
                    value=row==null?0:match(row,p)?1:-1;
                } else if(step==CHECK_LINK||step==RECHECK) {
                    value=user()==p.user?busy(p):-1;
                } else return;
                step=next(p,mode|step,value);
            }
            if(step==CLAIM&&claim(p,mgr,mode==TIMEOUT?AA_TIMEOUT:COMPLETE)) {
                boolean result=mgr.onWLDeviceDeleteDB(p.address,p.serial,p.user);
                log(result?"deferred database deletion completed":"deferred deletion not confirmed");
            }
        } catch(Exception error) {
            step=next(p,mode|FAILED,-1);
        } finally {
            if(step!=WAIT_AA)forget(p);
            if(step!=CLAIM&&logOn())Log.i(TAG,"delete end source="+p.type+" mode="+mode+" step="+step);
        }
    }
    static final class Finish implements Runnable {
        final DanpungProjectionDelete owner;final Pending pending;
        Finish(DanpungProjectionDelete owner,Pending pending) { this.owner=owner;this.pending=pending; }
        public void run() { owner.complete(pending,0); }
    }
    static final class Timeout implements Runnable {
        final DanpungProjectionDelete owner;final Pending pending;
        Timeout(DanpungProjectionDelete owner,Pending pending) { this.owner=owner;this.pending=pending; }
        public void run() { owner.complete(pending,TIMEOUT); }
    }
    static final class Recover implements Runnable {
        final DanpungProjectionDelete owner;final long attempt;
        Recover(DanpungProjectionDelete owner,long attempt) { this.owner=owner;this.attempt=attempt; }
        public void run() { owner.recover(attempt); }
    }
    @Override public void requestWLDeviceConnectStatusUpdate(WLDeviceInfo info,int state) {
        if(info==null)return; // eventMatch verifies transport and type in Rust.
        Pending request=null;
        synchronized(this) {
            String key=info.getWLDevUserType()+":"+normal(info.getWLDevBtAddr());
            Pending p=pending.get(key);
            if(p==null||!eventMatch(info,p)||!advance(p,STATUS,state)||pending.get(key)!=p)return;
            request=p;
        }
        scheduleEnd(request);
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
