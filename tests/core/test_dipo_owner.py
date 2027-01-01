#!/usr/bin/env python3
"""Clean-room host regression tests for DanpungProjectionOwner and DanpungProjectionDelete.

Covers all 11 unified session/generation/binder deliverables (#1, #2+Delete, #5, #6,
#39, #40, #41, #42, #49, #50, #62) using self-contained mock stubs compiled against
the real production Java sources in a temporary directory.
"""
from __future__ import annotations

import pathlib
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
OWNER_SRC = ROOT / "src" / "kr-projection-owner" / "DanpungProjectionOwner.java"
WIRELESS_SRC = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"
DELETE_SRC = ROOT / "src" / "kr-projection-delete" / "DanpungProjectionDelete.java"
APPEARANCE_SRC = ROOT / "src" / "kr-cpclimate" / "java" / "kr" / "danpung" / "cpc" / "CpAppearance.java"

STUBS: dict[str, str] = {
    "android/util/Log.java": """\
package android.util;
public final class Log {
    public static final java.util.ArrayList<String> lines = new java.util.ArrayList<String>();
    public static int i(String tag, String msg) { synchronized (lines) { lines.add(msg); } return 0; }
    public static int w(String tag, String msg) { return 0; }
    public static int e(String tag, String msg) { return 0; }
}
""",
    "android/os/RemoteException.java": """\
package android.os;
public class RemoteException extends Exception {
    public RemoteException() { super(); }
    public RemoteException(String msg) { super(msg); }
}
""",
    "android/os/IBinder.java": """\
package android.os;
public interface IBinder {
    interface DeathRecipient { void binderDied(); }
    boolean isBinderAlive();
    void linkToDeath(DeathRecipient recipient, int flags) throws RemoteException;
    boolean unlinkToDeath(DeathRecipient recipient, int flags);
}
""",
    "android/os/FakeBinder.java": """\
package android.os;
import java.util.ArrayList;
import java.util.List;
public class FakeBinder implements IBinder {
    public volatile boolean alive = true;
    public volatile boolean failLinkToDeath = false;
    public final List<DeathRecipient> recipients = new ArrayList<DeathRecipient>();
    public int linkCalls, unlinkCalls;
    public Runnable onAlive;
    @Override public boolean isBinderAlive() {
        if(onAlive!=null) { Runnable cb=onAlive;onAlive=null;cb.run(); }
        return alive;
    }
    @Override public synchronized void linkToDeath(DeathRecipient r, int flags) throws RemoteException {
        linkCalls++;
        if (failLinkToDeath || !alive) throw new RemoteException("dead binder");
        recipients.add(r);
    }
    @Override public synchronized boolean unlinkToDeath(DeathRecipient r, int flags) {
        unlinkCalls++;
        return recipients.remove(r);
    }
    public void die() {
        List<DeathRecipient> copy;
        synchronized (this) {
            alive = false;
            copy = new ArrayList<DeathRecipient>(recipients);
            recipients.clear();
        }
        for (DeathRecipient r : copy) r.binderDied();
    }
}
""",
    "android/os/ServiceManager.java": """\
package android.os;
import java.util.HashMap;
public final class ServiceManager {
    public static final HashMap<String, IBinder> services = new HashMap<String, IBinder>();
    public static IBinder getService(String name) { return services.get(name); }
    public static void setService(String name, IBinder binder) {
        if (binder == null) services.remove(name);
        else services.put(name, binder);
    }
    public static void reset() { services.clear(); }
}
""",
    "android/os/SystemProperties.java": """\
package android.os;
import java.util.HashMap;
public final class SystemProperties {
    public static final HashMap<String, String> props = new HashMap<String, String>();
    public static String get(String key) {
        String v = props.get(key);
        return v == null ? "" : v;
    }
    public static void set(String key, String value) { props.put(key, value); }
    public static void reset() { props.clear(); }
}
""",
    "android/os/SystemClock.java": """\
package android.os;
public class SystemClock {
    public static long T=123456L;
    public static long elapsedRealtime(){return T;}
    public static long uptimeMillis(){return T;}
}
""",
    "android/os/Message.java": """\
package android.os;
public class Message {
    public long when;
    public long getWhen(){return when;}
}
""",
    "android/os/Looper.java": """\
package android.os;
public final class Looper {
    public static final Looper MAIN = new Looper();
    public static Looper getMainLooper() { return MAIN; }
}
""",
    "android/os/HandlerThread.java": """\
package android.os;
public class HandlerThread extends Thread {
    public HandlerThread(String name) { super(name); }
    public boolean quit() { return true; }
    @Override public void start() { }
    public Looper getLooper() { return Looper.MAIN; }
}
""",
    "android/os/Handler.java": """\
package android.os;
import java.util.ArrayList;
import java.util.List;
public class Handler {
    public static final class Entry {
        public final Runnable task;
        public final long due;
        public final long seq;
        Entry(Runnable task, long due, long seq) { this.task = task; this.due = due; this.seq = seq; }
    }
    public static long nowMs = 0L;
    static long nextSeq = 0L;
    public boolean rejectPost = false;
    public static Runnable lastAppearancePush;
    public static int appearancePosts, acceptedAppearancePosts;
    public static boolean rejectAppearancePost;
    public synchronized void removeCallbacks(Runnable task) {
        queue.removeIf(entry -> entry.task == task);
    }
    public boolean rejectDelayed = false;
    public final List<Entry> queue = new ArrayList<Entry>();
    public Handler() { }
    public Handler(Looper looper) { }
    public synchronized boolean post(Runnable r) {
        if (rejectPost) return false;
        if (r.getClass().getSimpleName().equals("AppearancePush")) {
            appearancePosts++;
            if (rejectAppearancePost) return false;
            acceptedAppearancePosts++;
            lastAppearancePush = r;
        }
        queue.add(new Entry(r, nowMs, ++nextSeq));
        return true;
    }
    public synchronized boolean postDelayed(Runnable r, long delayMs) {
        if (rejectDelayed) return false;
        queue.add(new Entry(r, nowMs + Math.max(0L, delayMs), ++nextSeq));
        return true;
    }
    public void drainDue() {
        while (true) {
            Entry pick = null;
            int idx = -1;
            synchronized (this) {
                for (int i = 0; i < queue.size(); i++) {
                    Entry e = queue.get(i);
                    if (e.due <= nowMs) {
                        if (pick == null || e.due < pick.due || (e.due == pick.due && e.seq < pick.seq)) {
                            pick = e;
                            idx = i;
                        }
                    }
                }
                if (idx >= 0) queue.remove(idx);
            }
            if (pick == null) return;
            pick.task.run();
        }
    }
    public void advance(long ms) {
        long target = nowMs + ms;
        while (true) {
            Entry pick = null;
            int idx = -1;
            synchronized (this) {
                for (int i = 0; i < queue.size(); i++) {
                    Entry e = queue.get(i);
                    if (e.due <= target) {
                        if (pick == null || e.due < pick.due || (e.due == pick.due && e.seq < pick.seq)) {
                            pick = e;
                            idx = i;
                        }
                    }
                }
                if (idx >= 0) {
                    queue.remove(idx);
                    if (pick.due > nowMs) nowMs = pick.due;
                }
            }
            if (pick == null) break;
            pick.task.run();
        }
        nowMs = target;
    }
    public synchronized void clear() { queue.clear(); }
}
""",
    "android/content/IntentFilter.java": """\
package android.content;
public class IntentFilter {
    public final String action;
    public IntentFilter(String action) { this.action = action; }
    public void addAction(String action) { }
}
""",
    "android/content/Intent.java": """\
package android.content;
import java.util.HashMap;
public class Intent {
    public String action, pkg;
    public int flags;
    public final HashMap<String, Object> extras = new HashMap<String, Object>();
    public Intent() { }
    public Intent(String action) { this.action = action; }
    public String getAction() { return action; }
    public Intent setPackage(String p) { pkg = p; return this; }
    public Intent addFlags(int f) { flags |= f; return this; }
    public Intent setClassName(String p, String c) { pkg = p; return this; }
    public Intent putExtra(String k, int v) { extras.put(k, Integer.valueOf(v)); return this; }
    public Intent putExtra(String k, boolean v) { extras.put(k, Boolean.valueOf(v)); return this; }
    public Intent putExtra(String k, String v) { extras.put(k, v); return this; }
    public Intent putExtra(String k, Object v) { extras.put(k, v); return this; }
    public Intent putExtra(String k, long v) { extras.put(k, Long.valueOf(v)); return this; }
    public String getStringExtra(String k) {
        Object v = extras.get(k);
        return v instanceof String ? (String) v : null;
    }
    public long getLongExtra(String k, long def) {
        Object v = extras.get(k);
        return v instanceof Long ? ((Long) v).longValue() : def;
    }
    public Object getParcelableExtra(String k) { return extras.get(k); }
    public boolean getBooleanExtra(String k, boolean def) {
        Object v = extras.get(k);
        return v instanceof Boolean ? ((Boolean) v).booleanValue() : def;
    }
    public int getIntExtra(String k, int def) {
        Object v = extras.get(k);
        return v instanceof Integer ? ((Integer) v).intValue() : def;
    }
}
""",
    "android/content/BroadcastReceiver.java": """\
package android.content;
public abstract class BroadcastReceiver {
    public abstract void onReceive(Context context, Intent intent);
}
""",
    "android/os/Bundle.java": "package android.os; public class Bundle {}",
    "android/app/Activity.java": "package android.app; public class Activity extends android.content.Context {}",
    "com/daudio/app/dipo/ui/DipoActivity.java":
        "package com.daudio.app.dipo.ui; public final class DipoActivity extends android.app.Activity {}",
    "android/app/Application.java": """\
package android.app;
import android.os.Bundle;
public class Application extends android.content.Context {
    public interface ActivityLifecycleCallbacks {
        void onActivityCreated(Activity activity, Bundle state);
        void onActivityStarted(Activity activity);
        void onActivityResumed(Activity activity);
        void onActivityPaused(Activity activity);
        void onActivityStopped(Activity activity);
        void onActivitySaveInstanceState(Activity activity, Bundle state);
        void onActivityDestroyed(Activity activity);
    }
    public ActivityLifecycleCallbacks listener;
    public int registrations, removals;
    public void registerActivityLifecycleCallbacks(ActivityLifecycleCallbacks value) {
        registrations++;
        listener = value;
    }
    public void unregisterActivityLifecycleCallbacks(ActivityLifecycleCallbacks value) {
        removals++;
        if (listener == value) listener = null;
    }
}
""",
    "android/app/ActivityManager.java": """\
package android.app;
public class ActivityManager {
    public static class RunningTaskInfo { public android.content.ComponentName topActivity; }
    public java.util.List<RunningTaskInfo> getRunningTasks(int limit) { return null; }
}
""",
    "android/content/ComponentName.java": """\
package android.content;
public class ComponentName { public String getClassName() { return ""; } }
""",
    "android/content/Context.java": """\
package android.content;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
public class Context {
    public Object dipoService;
    public int registerReceiverCalls;
    public int unregisterReceiverCalls;
    public final List<Intent> broadcasts = new ArrayList<Intent>();
    public Context getApplicationContext() { return this; }
    public Object getSystemService(String name) {
        if ("dipo".equals(name)) return dipoService;
        return null;
    }
    public File getFilesDir() { return new File(System.getProperty("java.io.tmpdir")); }
    public String getPackageName() { return "com.daudio.app.dipo"; }
    public Intent registerReceiver(BroadcastReceiver r, IntentFilter f) { registerReceiverCalls++; return null; }
    public void unregisterReceiver(BroadcastReceiver r) { unregisterReceiverCalls++; }
    public void sendBroadcast(Intent intent) { broadcasts.add(intent); }
    public final List<Intent> openedApps = new ArrayList<Intent>();
    public void startActivity(Intent intent) { openedApps.add(intent); }
}
""",
    "android/media/AudioManager.java": """\
package android.media;
public class AudioManager { }
""",
    "android/bluetooth/BluetoothDevice.java": """\
package android.bluetooth;
public class BluetoothDevice {
    public static final String ACTION_BOND_STATE_CHANGED = "android.bluetooth.device.action.BOND_STATE_CHANGED";
    public static final String EXTRA_DEVICE = "android.bluetooth.device.extra.DEVICE";
    public static final String EXTRA_BOND_STATE = "android.bluetooth.device.extra.BOND_STATE";
    public static final String EXTRA_PREVIOUS_BOND_STATE = "android.bluetooth.device.extra.PREVIOUS_BOND_STATE";
    public static final int BOND_NONE = 10;
    public static final int BOND_BONDING = 11;
    public static final int BOND_BONDED = 12;
    public final String address;
    public int bondState = BOND_BONDED;
    public BluetoothDevice(String address) { this.address = address; }
    public String getAddress() { return address; }
    public int getBondState() { return bondState; }
}
""",
    "android/bluetooth/BluetoothAdapter.java": """\
package android.bluetooth;
import java.util.HashMap;
public class BluetoothAdapter {
    public static BluetoothAdapter instance = new BluetoothAdapter();
    public final HashMap<String, BluetoothDevice> devices = new HashMap<String, BluetoothDevice>();
    public static BluetoothAdapter getDefaultAdapter() { return instance; }
    public static boolean checkBluetoothAddress(String addr) {
        if (addr == null || addr.length() != 17) return false;
        for (int i = 0; i < 17; i++) {
            char c = addr.charAt(i);
            if ((i % 3) == 2) { if (c != ':') return false; }
            else {
                boolean hex = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f');
                if (!hex) return false;
            }
        }
        return true;
    }
    public BluetoothDevice getRemoteDevice(String addr) {
        BluetoothDevice d = devices.get(addr);
        if (d == null) { d = new BluetoothDevice(addr); devices.put(addr, d); }
        return d;
    }
    public void reset() { devices.clear(); }
}
""",
    "android/dipo/DiPOManager.java": """\
package android.dipo;
public class DiPOManager {
    public static final int STATUS_IAP2DISCONNECTED = 0;
    public static final int STATUS_IAP2CONNECTED = 1;
    public static final int STATUS_SESSION_INITIALIZED = 2;
    public static final int STATUS_SESSION_STARTED = 3;
    public static final int STATUS_SESSION_ACTIVATED = 4;
    public static final int STATUS_SESSION_FINALIZED = 5;
    public int mConnectStatus = STATUS_SESSION_FINALIZED;
    public boolean active;
    public int connectStatusOverride = -2;
    public RuntimeException connectStatusThrow;
    public int connectStatusCalls;
    public void setDiPOConnectStatus(int status) {
        mConnectStatus = status;
        active = (status == STATUS_SESSION_ACTIVATED);
    }
    public int getDiPOConnectStatus() {
        connectStatusCalls++;
        if (connectStatusThrow != null) throw connectStatusThrow;
        if (connectStatusOverride != -2) return connectStatusOverride;
        return active ? STATUS_SESSION_ACTIVATED : mConnectStatus;
    }
    public Runnable onActivatedRead;
    public boolean isDiPOActivated() {
        boolean result=getDiPOConnectStatus()==STATUS_SESSION_ACTIVATED;
        if (onActivatedRead!=null) {Runnable h=onActivatedRead; onActivatedRead=null; h.run();}
        return result;
    }
    public int getCurrentDiPOStat() { return active ? 1 : 0; }
    public DiPOMode mode = new DiPOMode();
    public DiPOMode getCurrentDiPOMode() { return mode; }
}
""",
    "android/dipo/DiPOMode.java": """\
package android.dipo;
public final class DiPOMode {
    public int phone, speech;
    public int getPhoneCall() { return phone; }
    public int getSpeech() { return speech; }
}
""",
    "android/phoneprojection/WLDeviceInfo.java": """\
package android.phoneprojection;
public class WLDeviceInfo {
    final String btAddr, name, mac, serial;
    final int userType, wldType, transferType;
    final boolean connected, onOff, support;
    public WLDeviceInfo(String btAddr, String name, String mac, String serial,
            int userType, int wldType, int transferType, boolean connected, boolean onOff, boolean support) {
        this.btAddr = btAddr; this.name = name; this.mac = mac; this.serial = serial;
        this.userType = userType; this.wldType = wldType; this.transferType = transferType;
        this.connected = connected; this.onOff = onOff; this.support = support;
    }
    public String getWLDevBtAddr() { return btAddr; }
    public String getWLDevName() { return name; }
    public String getWLDevMacAddr() { return mac; }
    public String getWLDevSerialNum() { return serial; }
    public int getWLDevUserType() { return userType; }
    public int getWLDType() { return wldType; }
    public int getWLTransferType() { return transferType; }
    public boolean getWLDOnOff() { return onOff; }
}
""",
    "android/phoneprojection/IPPActionListener.java": """\
package android.phoneprojection;
public interface IPPActionListener {
    void connectPP(int type, String address, String serial, int transfer);
    void disconnectPP(int type, String address, String serial, int transfer);
    void cancelConnectionPP(int type, String address, String serial, int transfer);
    void runningPP();
    abstract class Stub implements IPPActionListener { }
}
""",
    "android/phoneprojection/IWLDeviceListener.java": """\
package android.phoneprojection;
public interface IWLDeviceListener {
    void requestWLDeviceConnectStatusUpdate(WLDeviceInfo info, int state);
    boolean isCPAutoConnectionAvailableDevice(String address);
    void onCarPlaySupportOOB(boolean enabled);
    void requestConnectSPP(String address);
    void requestDisconnectSPP(String address);
    void requestWLDeviceDisconnectedByUser(WLDeviceInfo info);
    void requestWLDeviceInfoAdd(WLDeviceInfo info);
    void requestWLDeviceInfoUpdate(WLDeviceInfo info);
    void requestWLDeviceReadyStatusUpdate(WLDeviceInfo info, int ready);
    abstract class Stub implements IWLDeviceListener { }
}
""",
    "android/phoneprojection/IPPManager.java": """\
package android.phoneprojection;
import android.os.IBinder;
import java.util.IdentityHashMap;
public interface IPPManager {
    IBinder asBinder();
    void addPPActionListener(IPPActionListener listener) throws Exception;
    void addWLDeviceInfoListener(IWLDeviceListener listener) throws Exception;
    WLDeviceInfo getWLDeviceInfo(String address, String serial, int user) throws Exception;
    void requestWLDeviceInfoAdd(WLDeviceInfo info) throws Exception;
    void requestWLDeviceReadyStatusUpdate(WLDeviceInfo info, int ready) throws Exception;
    void requestWLDeviceConnectStatusUpdate(WLDeviceInfo info, int state) throws Exception;
    String getCPConnectedBTAddress() throws Exception;
    String getAAConnectedBTAddress() throws Exception;
    int getWLDeviceTransferType(String address, String serial) throws Exception;
    boolean isCPAutoConnectionAvailableDevice(String address) throws Exception;
    boolean onWLDeviceDeleteDB(String address, String serial, int user) throws Exception;
    final class Stub {
        public static final IdentityHashMap<IBinder, IPPManager> map = new IdentityHashMap<IBinder, IPPManager>();
        public static IPPManager fallback;
        public static IPPManager asInterface(IBinder binder) {
            if (binder == null) return null;
            IPPManager m = map.get(binder);
            return m != null ? m : fallback;
        }
        public static void reset() { map.clear(); fallback = null; }
    }
}
""",
    "com/hkmc/Feature.java": """\
package com.hkmc;
public final class Feature {
    public static boolean profiles = true;
    public static boolean hasFeature(String name) {
        if ("com.hkmc.software.user.profile".equals(name)) return profiles;
        return false;
    }
}
""",
    "com/hkmc/userprofile/UserProfileManager.java": """\
package com.hkmc.userprofile;
import android.content.Context;
public class UserProfileManager {
    public static int type = 0;
    public UserProfileManager(Context ctx) { }
    public static boolean deny;
    public static int errors;
    public int getUserType() {
        if(deny) { errors++;throw new IllegalStateException("profile unavailable"); }
        return type;
    }
}
""",
    "com/broadcom/bt/hfdevice/hfbtcm/HfDeviceBTCMManager.java": """\
package com.broadcom.bt.hfdevice.hfbtcm;
import java.util.HashSet;
public class HfDeviceBTCMManager {
    public final HashSet<String> sppUp = new HashSet<String>();
    public Runnable onProbe;
    public boolean IbtcmIsSppConnectedDevice(String addr) {
        if (onProbe!=null) {Runnable h=onProbe;onProbe=null;h.run();}
        return sppUp.contains(addr);
    }
}
""",
    "com/daudio/app/dipo/telechips/CarPlayReturn.java": """\
package com.daudio.app.dipo.telechips;
public enum CarPlayReturn {
    OK(0), ERROR(1), NOT_FOUND(15), NOT_INITIALIZED(17);
    final int v;
    CarPlayReturn(int v) { this.v = v; }
    public int getValue() { return v; }
}
""",
    "com/daudio/app/dipo/telechips/CarPlayService.java": """\
package com.daudio.app.dipo.telechips;
import android.content.Context;
import java.util.ArrayDeque;
public class CarPlayService extends Context {
    public final android.app.Application app = new android.app.Application();
    public android.app.Application getApplication() { return app; }
    public Runnable onConnect;
    public int connects, disconnects, reregisters;
    public String lastConnectId;
    public CarPlayReturn connectResult = CarPlayReturn.OK;
    public CarPlayReturn disconnectResult = CarPlayReturn.OK;
    public RuntimeException connectThrow;
    public final ArrayDeque<CarPlayReturn> disconnectQueue = new ArrayDeque<CarPlayReturn>();
    public CarPlayReturn connectCarPlay(String id) {
        connects++;
        if(onConnect!=null)onConnect.run();
        lastConnectId = id;
        if (connectThrow != null) throw connectThrow;
        return connectResult;
    }
    public CarPlayReturn disconnectCarPlay() {
        disconnects++;
        if (!disconnectQueue.isEmpty()) return disconnectQueue.poll();
        return disconnectResult;
    }
    public CarPlayReturn reregisterBonjourRecord() {
        reregisters++;
        return CarPlayReturn.OK;
    }
}
""",
    "com/daudio/app/dipo/service/DipoService.java": """\
package com.daudio.app.dipo.service;
public class DipoService {
    public static DipoService at;
    public boolean jo, gD, hK;
    public static final class KeyMode {
        public int screen = 1;
        public int getScreen() { return screen; }
        public int getCallStatus() { return 0; }
        public int getPhoneCall() { return 0; }
        public boolean isRearViewOn() { return false; }
        public Runnable afterRead;
        public Object dw = new Object();
        public boolean bf() {
            if (afterRead != null) afterRead.run();
            return false;
        }
    }
    public KeyMode dY, fI, gi;
    public static int stopDipoMsgs;
    public void b(int msg, long delay) {
        if (msg == 0x1c) stopDipoMsgs++;
    }
    public static void reset() {
        at = new DipoService();
        stopDipoMsgs = 0;
    }
}
""",
    "com/daudio/app/dipo/e/b.java": """\
package com.daudio.app.dipo.e;
public class b {
    public static int calls;
    public static boolean last;
    public void setNightMode(boolean night) { calls++; last = night; }
}
""",
    "com/daudio/app/dipo/service/j.java": "package com.daudio.app.dipo.service; public class j { }\n",
    "com/daudio/app/dipo/service/ao.java": "package com.daudio.app.dipo.service; public class ao { }\n",
    "com/daudio/app/dipo/f/c.java": "package com.daudio.app.dipo.f; public class c { }\n",
    "com/daudio/app/dipo/i/h.java": "package com.daudio.app.dipo.i; public class h { }\n",
    "com/daudio/app/dipo/i/e.java": "package com.daudio.app.dipo.i; public class e { }\n",
    "com/hkmc/mode/ModeManager.java": "package com.hkmc.mode; public class ModeManager { }\n",
    "com/hkmc/pgs/PgsManager.java": "package com.hkmc.pgs; public class PgsManager { }\n",
    "com/tcc/iap2/IIap2Service.java": """\
package com.tcc.iap2;
public interface IIap2Service {
    boolean Iap2SvcNowPlayingStart();
}
""",
    "com/ev6/cpwl/Bridge.java": """\
package com.ev6.cpwl;
import android.os.Handler;
import com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager;
import java.util.ArrayList;
import java.util.List;
public final class Bridge {
    public static Handler sHandler = new Handler();
    public static com.tcc.iap2.IIap2Service sIap2;
    public static HfDeviceBTCMManager sBtcm = new HfDeviceBTCMManager();
    public static boolean sUsb, sSession, sCpClient, sCpWireless, sCpConnected;
    public static String sAddr;
    public static final List<String> sppUps = new ArrayList<String>();
    public static final List<String> scheduled = new ArrayList<String>();
    public static int sppAttachedCount;
    public static int cpFinalizedCalls;
    public static Handler handler() { return sHandler; }
    public static void onSppUp(String addr) {
        sppUps.add(addr);
        if (DanpungProjectionOwner.allowAuto(addr)) sppAttachedCount++;
    }
    public static void scheduleSppConnect(String addr) { scheduled.add(addr); }
    static android.content.Context context() { return null; }
    static void ensureHotspot(android.content.Context context) { }
    public static void onCpSessionFinalized(int transport) {
        cpFinalizedCalls++;
        sCpWireless = false;
        sCpClient = false;
        sCpConnected = false;
    }
    public static void reset() {
        sHandler = new Handler();
        sIap2 = null;
        sBtcm = new HfDeviceBTCMManager();
        sUsb = sSession = sCpClient = sCpWireless = sCpConnected = false;
        sAddr = null;
        sppUps.clear();
        scheduled.clear();
        sppAttachedCount = 0;
        cpFinalizedCalls = 0;
    }
}
""",
    "kr/danpung/cpc/DanpungClimate.java": """\
package kr.danpung.cpc;
public final class DanpungClimate {
    public static int finalizedCalls;
    public static int publishScreenWidth(Object cp) { return 0; }
    public static void panelChanged() {}
    public static void attach(Object cp) { }
    public static Runnable duringFinal;
    public static void finalized(int tr) {
        finalizedCalls++;
        Runnable hook = duringFinal;
        duringFinal = null;
        if (hook != null) hook.run();
    }
    public static void reset() { finalizedCalls = 0; duringFinal = null; }
}
""",
    "kr/danpung/cpc/DanpungTheme.java": """\
package kr.danpung.cpc;
import android.os.Handler;
public final class DanpungTheme {
    public static final long OVERLAP_HOLD_MS = 2000L;
    public static boolean enabled = true;
    public static long createdCount, finalizedCount;
    public static long overlapSinceMs = -1L;
    public static int channelEndCalls;
    public static int lastEndOwnerDisconnect = -99;
    public static int cancelPreSessionCalls;
    public static int noteWirelessBootstrapCalls;
    public static int publishAppearanceCalls, sessionFailedNotes;
    public static int lastAppearanceMode = -1, lastAppearanceSetting = -1;
    public static boolean publishAppearance(java.io.File dir, int mode, int setting) {
        publishAppearanceCalls++; lastAppearanceMode = mode; lastAppearanceSetting = setting; return true;
    }
    public static void noteSessionFailed() { sessionFailedNotes++; }
    public static void attach(Object cp) { }
    public static void detach(Object cp) { }
    public static Runnable duringCancel;
    public static void cancelPreSession() {
        cancelPreSessionCalls++;
        Runnable changed=duringCancel;
        duringCancel=null;
        if(changed!=null)changed.run();
    }
    public static void noteWirelessBootstrap() { noteWirelessBootstrapCalls++; }
    public static Runnable duringOffer;
    public static boolean attachMayWait() {
        Runnable swap=duringOffer;
        duringOffer=null;
        if(swap!=null)swap.run();
        return false;
    }
    public static void attachHeld(long ageMs, boolean held, int end) { }
    public static long openSessions() {
        return createdCount > finalizedCount ? createdCount - finalizedCount : 0L;
    }
    public static void created() {
        if (!enabled) return;
        long now = Handler.nowMs;
        createdCount++;
        if (createdCount - finalizedCount > 2L) finalizedCount = createdCount - 2L;
        if (openSessions() > 1L) overlapSinceMs = now;
    }
    public static void started(int tr) { }
    public static boolean finishCurrent(int tr, int disc) {
        if (!enabled) {
            lastEndOwnerDisconnect = disc;
            return true;
        }
        long now = Handler.nowMs;
        if (openSessions() > 1L && overlapSinceMs >= 0L && (now < overlapSinceMs || now - overlapSinceMs > OVERLAP_HOLD_MS)) {
            finalizedCount = createdCount - 1L;
            overlapSinceMs = -1L;
        }
        if (createdCount > finalizedCount) finalizedCount++;
        if (openSessions() > 0L) return false;
        overlapSinceMs = -1L;
        lastEndOwnerDisconnect = disc;
        channelEndCalls++;
        return true;
    }
    public static void reset(boolean on) {
        enabled = on;
        createdCount = finalizedCount = 0L;
        overlapSinceMs = -1L;
        channelEndCalls = 0;
        lastEndOwnerDisconnect = -99;
        cancelPreSessionCalls = 0;duringCancel=null;
        noteWirelessBootstrapCalls = 0;
        publishAppearanceCalls = sessionFailedNotes = 0;
        lastAppearanceMode = lastAppearanceSetting = -1;
    }
}
""",
    "com/android/settings2/bluetooth/aW.java": """\
package com.android.settings2.bluetooth;
public class aW {
    public int disconnectCalls;
    public void ch() { disconnectCalls++; }
}
""",
    "com/ev6/cpwl/DeleteTestHelper.java": """\
package com.ev6.cpwl;
import android.content.Context;
import android.dipo.DiPOManager;
import android.os.FakeBinder;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.phoneprojection.IPPManager;
import android.phoneprojection.IWLDeviceListener;
import android.phoneprojection.WLDeviceInfo;
import com.android.settings2.bluetooth.DanpungProjectionDelete;
import com.android.settings2.bluetooth.aW;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DeleteTestHelper {
    static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }

    public static void runDeleteBinderTests() throws Exception {
        final String A = "AA:BB:CC:DD:EE:01";
        ServiceManager.reset();
        IPPManager.Stub.reset();
        Field instField = DanpungProjectionDelete.class.getDeclaredField("instance");
        instField.setAccessible(true);
        instField.set(null, null);

        Context ctx = new Context();
        DiPOManager dipo = new DiPOManager();
        dipo.active = true;
        ctx.dipoService = dipo;

        // Binder A -> Binder B replacement, late death of A, concurrency, dead binder, BIND_UNKNOWN, null asBinder, proxy null
        FakeBinder bA = new FakeBinder();
        final int[] addA = {0};
        IPPManager mA = makeDeletePp(bA, A, addA, null, null, false);
        ServiceManager.setService("phoneprojection", bA);
        IPPManager.Stub.map.put(bA, mA);

        aW aw = new aW();
        check(DanpungProjectionDelete.maybeDelete(ctx, aw, A), "maybeDelete on A");
        check(addA[0] == 1, "A registered 1x");

        Object del = instField.get(null);
        Method reg2 = DanpungProjectionDelete.class.getDeclaredMethod("register", IBinder.class, IPPManager.class);
        reg2.setAccessible(true);
        Method reg1 = DanpungProjectionDelete.class.getDeclaredMethod("register", IPPManager.class);
        reg1.setAccessible(true);

        // Same live binder A -> 0 duplicates
        check(Boolean.TRUE.equals(reg2.invoke(del, bA, mA)), "same A returns true");
        check(addA[0] == 1, "same A adds 0 duplicates");

        // Replace with Binder B while A has NOT yet sent binderDied
        FakeBinder bB = new FakeBinder();
        final int[] addB = {0};
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        IPPManager mB = makeDeletePp(bB, A, addB, entered, release, false);
        ServiceManager.setService("phoneprojection", bB);
        IPPManager.Stub.map.put(bB, mB);

        // Concurrent calls to same live Binder B -> 1 registration total, 0 duplicates
        final AtomicBoolean r1 = new AtomicBoolean(false);
        final AtomicBoolean r2 = new AtomicBoolean(false);
        Thread t1 = new Thread(new Runnable() {
            public void run() {
                try { r1.set(Boolean.TRUE.equals(reg2.invoke(del, bB, mB))); } catch (Exception e) { throw new RuntimeException(e); }
            }
        });
        Thread t2 = new Thread(new Runnable() {
            public void run() {
                try { r2.set(Boolean.TRUE.equals(reg2.invoke(del, bB, mB))); } catch (Exception e) { throw new RuntimeException(e); }
            }
        });
        t1.start();
        check(entered.await(5, TimeUnit.SECONDS), "t1 entered addWLDeviceInfoListener");
        t2.start();
        Thread.sleep(50);
        release.countDown();
        t1.join(5000);
        t2.join(5000);
        check(r1.get() && r2.get(), "both concurrent callers confirmed");
        check(addB[0] == 1, "B registered exactly 1x under concurrency, got " + addB[0]);
        check(bA.unlinkCalls >= 1, "old binder A unlinked");

        // Late binderDied on A after B is bound -> B must remain registered (0 unregister, 0 re-register)
        bA.die();
        check(Boolean.TRUE.equals(reg2.invoke(del, bB, mB)), "B still confirmed after late A death");
        check(addB[0] == 1, "late A death caused 0 B re-registrations");

        // Dead binder C before registration (linkToDeath throws RemoteException) -> 0 add calls
        FakeBinder bDead = new FakeBinder();
        bDead.failLinkToDeath = true;
        final int[] addDead = {0};
        IPPManager mDead = makeDeletePp(bDead, A, addDead, null, null, false);
        ServiceManager.setService("phoneprojection", bDead);
        IPPManager.Stub.map.put(bDead, mDead);
        check(Boolean.FALSE.equals(reg2.invoke(del, bDead, mDead)), "dead binder returns false");
        check(addDead[0] == 0, "dead binder had 0 add calls");

        // Death notification can lag the addWLDeviceInfoListener reply.
        final FakeBinder lost=new FakeBinder();
        final IPPManager late=(IPPManager)Proxy.newProxyInstance(DeleteTestHelper.class.getClassLoader(),
            new Class<?>[]{IPPManager.class},(self,m,argv)->{
                if("addWLDeviceInfoListener".equals(m.getName())) { lost.alive=false;return null; }
                if("asBinder".equals(m.getName()))return lost;
                throw new AssertionError(m.getName());
            });
        ServiceManager.setService("phoneprojection",lost);
        IPPManager.Stub.map.put(lost,late);
        check(Boolean.FALSE.equals(reg2.invoke(del,lost,late)),"listener must survive its registration");

        // Live binder D throws during addWLDeviceInfoListener -> BIND_UNKNOWN, 0 duplicate add on live D
        FakeBinder bD = new FakeBinder();
        final int[] addD = {0};
        IPPManager mD = makeDeletePp(bD, A, addD, null, null, true);
        ServiceManager.setService("phoneprojection", bD);
        IPPManager.Stub.map.put(bD, mD);
        boolean threw = false;
        try { reg2.invoke(del, bD, mD); } catch (Exception e) { threw = true; }
        check(threw && addD[0] == 1, "D failed on first try");
        check(Boolean.FALSE.equals(reg2.invoke(del, bD, mD)), "BIND_UNKNOWN returns false on same live D");
        check(addD[0] == 1, "BIND_UNKNOWN prevents duplicate add on live D");
        // Recovery when D dies and E replaces D
        bD.die();
        FakeBinder bE = new FakeBinder();
        final int[] addE = {0};
        IPPManager mE = makeDeletePp(bE, A, addE, null, null, false);
        ServiceManager.setService("phoneprojection", bE);
        IPPManager.Stub.map.put(bE, mE);
        check(Boolean.TRUE.equals(reg2.invoke(del, bE, mE)), "E recovers after D dies");
        check(addE[0] == 1, "E registered 1x");

        // C1-07: Concurrent waiter holding stale dbA while ServiceManager swaps to dbB & T3 confirms dbB
        // while dbA.isBinderAlive() is STILL true -> T2 MUST NOT overwrite dbB with stale dbA!
        final FakeBinder dbA = new FakeBinder();
        final int[] dAddA = {0};
        final CountDownLatch dEnterA = new CountDownLatch(1);
        final CountDownLatch dRelA = new CountDownLatch(1);
        final IPPManager dmA = makeDeletePp(dbA, A, dAddA, dEnterA, dRelA, false);
        ServiceManager.setService("phoneprojection", dbA);
        IPPManager.Stub.map.put(dbA, dmA);
        Thread dt1 = new Thread(new Runnable() {
            public void run() { try { reg2.invoke(del, dbA, dmA); } catch (Exception e) { throw new RuntimeException(e); } }
        });
        Thread dt2 = new Thread(new Runnable() {
            public void run() { try { reg2.invoke(del, dbA, dmA); } catch (Exception e) { throw new RuntimeException(e); } }
        });
        dt1.start();
        check(dEnterA.await(5, TimeUnit.SECONDS), "C1-07 dt1 entered addWLDeviceInfoListener on dbA");
        dt2.start();
        Thread.sleep(40); // dt2 is now in wait(200L) holding stale dbA
        // ServiceManager restarts to dbB while dbA.alive is still true, and T3 binds & confirms dbB!
        final FakeBinder dbB = new FakeBinder();
        final int[] dAddB = {0};
        final IPPManager dmB = makeDeletePp(dbB, A, dAddB, null, null, false);
        ServiceManager.setService("phoneprojection", dbB);
        IPPManager.Stub.map.put(dbB, dmB);
        check(Boolean.TRUE.equals(reg2.invoke(del, dbB, dmB)), "C1-07 T3 binds dbB");
        dRelA.countDown();
        dt1.join(5000);
        dt2.join(5000);
        check(dAddA[0] == 1, "C1-07 dbA registered 1x, got " + dAddA[0]);
        check(dAddB[0] == 1, "C1-07 dbB registered 1x, got " + dAddB[0]);
        check(Boolean.TRUE.equals(reg2.invoke(del, dbB, dmB)) && dAddB[0] == 1,
                "C1-07 next call on dbB adds 0 duplicates");

        // Host stub compatibility: manager.asBinder() == null + proxy IBinder returning null for isBinderAlive()
        IBinder nullProxy = (IBinder) Proxy.newProxyInstance(
                DeleteTestHelper.class.getClassLoader(),
                new Class<?>[]{IBinder.class},
                (p, m, args) -> null);
        final int[] addProxy = {0};
        IPPManager mNullBinder = makeDeletePp(null, A, addProxy, null, null, false);
        ServiceManager.setService("phoneprojection", nullProxy);
        IPPManager.Stub.map.put(nullProxy, mNullBinder);
        check(Boolean.TRUE.equals(reg1.invoke(del, mNullBinder)), "host stub asBinder()==null + proxy binder works");
        check(addProxy[0] == 1, "proxy binder registered 1x");
        check(Boolean.TRUE.equals(reg1.invoke(del, mNullBinder)), "proxy binder idempotent");
        check(addProxy[0] == 1, "proxy binder 0 duplicates");
    }

    public static void runCycle2DeleteTests() throws Exception {
        final String A = "AA:BB:CC:DD:EE:01";
        Field instField = DanpungProjectionDelete.class.getDeclaredField("instance");
        instField.setAccessible(true);
        Field workerField = DanpungProjectionDelete.class.getDeclaredField("worker");
        workerField.setAccessible(true);
        Method reg2 = DanpungProjectionDelete.class.getDeclaredMethod("register", IBinder.class, IPPManager.class);
        reg2.setAccessible(true);

        // C2-02 REPRO-2a (1): PPService restarts bA -> bB before status=4 -> Delete re-registers on bB and deletes on status=4!
        ServiceManager.reset();
        IPPManager.Stub.reset();
        instField.set(null, null);
        Context ctx = new Context();
        DiPOManager dipo = new DiPOManager();
        dipo.active = true;
        ctx.dipoService = dipo;
        FakeBinder bA = new FakeBinder();
        final int[] addA = {0}, delA = {0};
        final IWLDeviceListener[] listenerB = {null};
        IPPManager mA = makeFullDeletePp(bA, A, addA, delA, null, null, null);
        ServiceManager.setService("phoneprojection", bA);
        IPPManager.Stub.map.put(bA, mA);
        aW aw = new aW();
        check(DanpungProjectionDelete.maybeDelete(ctx, aw, A), "C2-02(2a1) maybeDelete held on bA");
        DanpungProjectionDelete delObj = (DanpungProjectionDelete) instField.get(null);
        android.os.Handler delWorker = (android.os.Handler) workerField.get(delObj);
        FakeBinder bB = new FakeBinder();
        final int[] addB = {0}, delB = {0};
        IPPManager mB = makeFullDeletePp(bB, A, addB, delB, listenerB, null, null);
        ServiceManager.setService("phoneprojection", bB);
        IPPManager.Stub.map.put(bB, mB);
        bA.die(); // triggers Recover on worker
        delWorker.drainDue();
        check(addB[0] == 1 && listenerB[0] != null, "C2-02(2a1) Delete re-attached listener on replacement bB");
        check(delB[0] == 0, "C2-02(2a1) not deleted while CP still active");
        dipo.active = false;
        listenerB[0].requestWLDeviceConnectStatusUpdate(
                new WLDeviceInfo(A, "Phone", "02:00:00:00:00:01", "ID-A", 0, 1, 1, false, true, true), 4);
        delWorker.drainDue();
        check(delB[0] == 1, "C2-02(2a1) deleted 1x on status=4 after bB restart, got " + delB[0]);

        // C2-02 REPRO-2a (2): CP already ended across restart gap (dipo.active==false before bB recovers) -> Finish runs 1x!
        ServiceManager.reset();
        IPPManager.Stub.reset();
        instField.set(null, null);
        dipo.active = true;
        FakeBinder bA2 = new FakeBinder();
        final int[] addA2 = {0}, delA2 = {0};
        IPPManager mA2 = makeFullDeletePp(bA2, A, addA2, delA2, null, null, null);
        ServiceManager.setService("phoneprojection", bA2);
        IPPManager.Stub.map.put(bA2, mA2);
        check(DanpungProjectionDelete.maybeDelete(ctx, aw, A), "C2-02(2a2) maybeDelete held");
        delObj = (DanpungProjectionDelete) instField.get(null);
        delWorker = (android.os.Handler) workerField.get(delObj);
        FakeBinder bB2 = new FakeBinder();
        final int[] addB2 = {0}, delB2 = {0};
        IPPManager mB2 = makeFullDeletePp(bB2, A, addB2, delB2, null, null, null);
        ServiceManager.setService("phoneprojection", bB2);
        IPPManager.Stub.map.put(bB2, mB2);
        dipo.active = false; // CP already ended before bB recovers!
        bA2.die();
        delWorker.drainDue();
        check(addB2[0] == 1 && delB2[0] == 1, "C2-02(2a2) recovered and deleted 1x across restart gap: add=" + addB2[0] + " del=" + delB2[0]);

        // C2-02 (2a3): recover() MUST ignore Pending whose disconnectInitiated==false (pre-owner.ch() race guard)
        ServiceManager.reset();
        IPPManager.Stub.reset();
        instField.set(null, null);
        dipo.active = true;
        FakeBinder bA2g = new FakeBinder();
        final int[] addA2g = {0}, delA2g = {0};
        IPPManager mA2g = makeFullDeletePp(bA2g, A, addA2g, delA2g, null, null, null);
        ServiceManager.setService("phoneprojection", bA2g);
        IPPManager.Stub.map.put(bA2g, mA2g);
        final FakeBinder bB2g = new FakeBinder();
        final int[] addB2g = {0}, delB2g = {0};
        final IPPManager mB2g = makeFullDeletePp(bB2g, A, addB2g, delB2g, null, null, null);
        // Re-enter through an actual ch() call, without mutating a ticket
        // after the fact. Recovery must not consume the early end.
        aW reentrant = new aW() {
            @Override public void ch() {
                super.ch();
                try {
                    Object instance = instField.get(null);
                    android.os.Handler worker = (android.os.Handler) workerField.get(instance);
                    Field field = DanpungProjectionDelete.class.getDeclaredField("pending");
                    field.setAccessible(true);
                    java.util.Map<?, ?> pending = (java.util.Map<?, ?>) field.get(instance);
                    Object before = pending.get("0:" + A);
                    check(before != null, "C2-02(2a3) pending present");
                    ServiceManager.setService("phoneprojection", bB2g);
                    IPPManager.Stub.map.put(bB2g, mB2g);
                    dipo.active = false;
                    bA2g.die();
                    worker.drainDue();
                    check(addB2g[0] == 1 && delB2g[0] == 0 && pending.get("0:" + A) == before,
                            "C2-02(2a3) recovery before ch returned retired the pending ticket");
                } catch (Exception e) { throw new AssertionError(e); }
            }
        };
        check(DanpungProjectionDelete.maybeDelete(ctx, reentrant, A), "C2-02(2a3) maybeDelete held");
        delObj = (DanpungProjectionDelete) instField.get(null);
        delWorker = (android.os.Handler) workerField.get(delObj);
        delWorker.drainDue();
        check(reentrant.disconnectCalls == 1 && delB2g[0] == 0, "C2-02(2a3) no finish queued before ch returned");
        Method recoverMethod = DanpungProjectionDelete.class.getDeclaredMethod("recover", Long.TYPE);
        recoverMethod.setAccessible(true);
        recoverMethod.invoke(delObj, Long.valueOf(1L));
        delWorker.drainDue();
        check(delB2g[0] == 1, "C2-02(2a3) recover finished 1x once disconnectInitiated==true: del=" + delB2g[0]);

        // C2-02 REPRO-2b (i): Fresh state=3 after disconnectInitiated cancels un-ended Pending (0 spontaneous delete later)
        ServiceManager.reset();
        IPPManager.Stub.reset();
        instField.set(null, null);
        dipo.active = true;
        FakeBinder b3 = new FakeBinder();
        final int[] add3 = {0}, del3 = {0};
        final IWLDeviceListener[] l3 = {null};
        IPPManager m3 = makeFullDeletePp(b3, A, add3, del3, l3, null, null);
        ServiceManager.setService("phoneprojection", b3);
        IPPManager.Stub.map.put(b3, m3);
        check(DanpungProjectionDelete.maybeDelete(ctx, aw, A), "C2-02(2b-i) maybeDelete held");
        delObj = (DanpungProjectionDelete) instField.get(null);
        delWorker = (android.os.Handler) workerField.get(delObj);
        WLDeviceInfo recA = new WLDeviceInfo(A, "Phone", "02:00:00:00:00:01", "ID-A", 0, 1, 1, false, true, true);
        l3[0].requestWLDeviceConnectStatusUpdate(recA, 3); // session stayed alive / reconnected!
        dipo.active = false;
        l3[0].requestWLDeviceConnectStatusUpdate(recA, 4); // normal disconnect later
        delWorker.drainDue();
        check(del3[0] == 0, "C2-02(2b-i) state=3 cancelled un-ended Pending (0 spontaneous delete), got " + del3[0]);

        // C2-02 REPRO-2b (ii): CP 15s fail-closed timeout clears un-ended Pending with 0 forced DB deletes
        ServiceManager.reset();
        IPPManager.Stub.reset();
        instField.set(null, null);
        dipo.active = true;
        FakeBinder b4 = new FakeBinder();
        final int[] add4 = {0}, del4 = {0};
        final IWLDeviceListener[] l4 = {null};
        IPPManager m4 = makeFullDeletePp(b4, A, add4, del4, l4, null, null);
        ServiceManager.setService("phoneprojection", b4);
        IPPManager.Stub.map.put(b4, m4);
        check(DanpungProjectionDelete.maybeDelete(ctx, aw, A), "C2-02(2b-ii) maybeDelete held");
        delObj = (DanpungProjectionDelete) instField.get(null);
        delWorker = (android.os.Handler) workerField.get(delObj);
        delWorker.advance(15000); // 15s fail-closed timeout fires
        check(del4[0] == 0, "C2-02(2b-ii) 15s timeout did NOT force delete active CP");
        dipo.active = false;
        l4[0].requestWLDeviceConnectStatusUpdate(recA, 4); // normal disconnect 30 min later
        delWorker.drainDue();
        check(del4[0] == 0, "C2-02(2b-ii) 0 spontaneous delete after 15s timeout cleared Pending");

        // C2-02 REPRO-2b (iii): Non-held maybeDelete returning false clears stale Pending
        ServiceManager.reset();
        IPPManager.Stub.reset();
        instField.set(null, null);
        dipo.active = true;
        FakeBinder b5 = new FakeBinder();
        final int[] add5 = {0}, del5 = {0};
        final IWLDeviceListener[] l5 = {null};
        IPPManager m5 = makeFullDeletePp(b5, A, add5, del5, l5, null, null);
        ServiceManager.setService("phoneprojection", b5);
        IPPManager.Stub.map.put(b5, m5);
        check(DanpungProjectionDelete.maybeDelete(ctx, aw, A), "C2-02(2b-iii) held");
        delObj = (DanpungProjectionDelete) instField.get(null);
        delWorker = (android.os.Handler) workerField.get(delObj);
        dipo.active = false;
        check(!DanpungProjectionDelete.maybeDelete(ctx, aw, A), "C2-02(2b-iii) inactive returns false (stock path)");
        l5[0].requestWLDeviceConnectStatusUpdate(recA, 4);
        delWorker.drainDue();
        check(del5[0] == 0, "C2-02(2b-iii) stale Pending cleared on false return");

        // A profile or the listener can change during the final isDiPOActivated call.
        StringBuilder staleDelete=new StringBuilder();
        for(int n=0;n<10;n++) {
            ServiceManager.reset();
            IPPManager.Stub.reset();
            instField.set(null,null);
            com.hkmc.userprofile.UserProfileManager.type=0;
            final DiPOManager state=new DiPOManager();
            state.active=true;
            ctx.dipoService=state;
            final IWLDeviceListener[] acquired={null};
            final int[] calls={0},steps={0};
            final int change=n;
            final FakeBinder endpoint=new FakeBinder() {
                // The last liveness probe must not freeze an old profile or service.
                @Override public boolean isBinderAlive() {
                    if(steps[0]==2) {
                        if(change==6)com.hkmc.userprofile.UserProfileManager.type=1;
                        if(change==7)ServiceManager.setService("phoneprojection",new FakeBinder());
                        if(change==8)ServiceManager.setService("phoneprojection",null);
                        if(change==9)die();
                    }
                    return alive;
                }
            };
            IPPManager current=makeFullDeletePp(endpoint,A,new int[]{0},calls,acquired,null,null);
            ServiceManager.setService("phoneprojection",endpoint);
            IPPManager.Stub.map.put(endpoint,current);
            check(DanpungProjectionDelete.maybeDelete(ctx,aw,A),"R1 wait for a confirmed end");
            final WLDeviceInfo sameRow=new WLDeviceInfo(A,"Phone","02:00:00:00:00:01","ID-A",0,1,1,false,true,true);
            state.active=false;
            state.onActivatedRead=new Runnable(){public void run() {
                steps[0]++;
                state.onActivatedRead=new Runnable() {public void run(){
                    steps[0]++;
                    if(change==1)com.hkmc.userprofile.UserProfileManager.type=1;
                    if(change==2)acquired[0].requestWLDeviceConnectStatusUpdate(sameRow,3);
                    if(change==3)ServiceManager.setService("phoneprojection",new FakeBinder());
                    if(change==4)acquired[0].requestWLDeviceConnectStatusUpdate(sameRow,2);
                    if(change==5)ServiceManager.setService("phoneprojection",null);
                }};
            }};
            acquired[0].requestWLDeviceConnectStatusUpdate(sameRow,4);
            android.os.Handler worker=(android.os.Handler)workerField.get(instField.get(null));
            worker.drainDue();
            worker.advance(16000);
            check(steps[0]==2,"R1 last read "+n);
            if(calls[0]!=(n==0?1:0))staleDelete.append(" ").append(n).append("=").append(calls[0]);
        }
        for(int n=0;n<12;n++) {
            final int change=n;
            final boolean aa=n<5;
            ServiceManager.reset();
            IPPManager.Stub.reset();
            instField.set(null,null);
            com.hkmc.userprofile.UserProfileManager.type=0;
            android.os.SystemProperties.set("persist.danpung.delete.aa",aa?"1":"");
            final DiPOManager state=new DiPOManager();state.active=!aa;ctx.dipoService=state;
            final IWLDeviceListener[] captured={null};
            final int[] calls={0},reads={0};
            final FakeBinder endpoint=new FakeBinder();
            final WLDeviceInfo original=new WLDeviceInfo(A,"Phone","02:00:00:00:00:01","ID-A",0,aa?2:1,1,false,true,true);
            IPPManager current=(IPPManager)Proxy.newProxyInstance(DeleteTestHelper.class.getClassLoader(),
                    new Class<?>[]{IPPManager.class}, (self,method,argv)->{
                String name=method.getName();
                if("asBinder".equals(name))return endpoint;
                if("addWLDeviceInfoListener".equals(name)) {
                    captured[0]=(IWLDeviceListener)argv[0];
                    if(change==8)com.hkmc.userprofile.UserProfileManager.type=1;
                    if(change==9)captured[0].requestWLDeviceConnectStatusUpdate(original,4);
                    return null;
                }
                if("getWLDeviceInfo".equals(name)) {
                    reads[0]++;
                    if(reads[0]>1&&change==2)return new WLDeviceInfo(A,"Replacement","02:00:00:00:00:02","ID-B",0,2,1,false,true,true);
                    if(reads[0]>1&&change==3)captured[0].requestWLDeviceConnectStatusUpdate(original,3);
                    if(reads[0]>1&&change==4)ServiceManager.setService("phoneprojection",new FakeBinder());
                    return original;
                }
                if(change==10&&"getCPConnectedBTAddress".equals(name)
                        ||change==11&&"getWLDeviceTransferType".equals(name))throw new android.os.RemoteException("restart");
                if("getWLDeviceTransferType".equals(name))return 1;
                if("getAAConnectedBTAddress".equals(name))return aa?A:"";
                if("getCPConnectedBTAddress".equals(name))return aa?"":A;
                if("isCPAutoConnectionAvailableDevice".equals(name))return true;
                if("onWLDeviceDeleteDB".equals(name)){
                    calls[0]++;
                    check("ID-A".equals(argv[1])&&((Integer)argv[2])==0,"R1 precise deletion target");return true;
                }
                throw new AssertionError(name);
            });
            ServiceManager.setService("phoneprojection",endpoint);IPPManager.Stub.map.put(endpoint,current);
            aW selected=new aW(){
                @Override public void ch(){
                    disconnectCalls++;
                    if(change==9)state.active=false;
                    if(change>=5&&change<=7) {
                        state.active=false;
                        captured[0].requestWLDeviceConnectStatusUpdate(original,4);
                        if(change==6)captured[0].requestWLDeviceConnectStatusUpdate(original,2);
                        if(change==7)throw new IllegalStateException("lost disconnect");
                    }
                }
            };
            check(DanpungProjectionDelete.maybeDelete(ctx,selected,A),"R1 held action "+change);
            if(change>=10) {
                check(selected.disconnectCalls==0&&calls[0]==0&&captured[0]==null,"CP identity unavailable");
                continue;
            }
            if(change==1)com.hkmc.userprofile.UserProfileManager.type=1;
            android.os.Handler worker=(android.os.Handler)workerField.get(instField.get(null));
            worker.drainDue();worker.advance(16000);
            check(selected.disconnectCalls==(change==8?0:1),"R1 stale disconnect "+change);
            check(calls[0]==(change==0||change==5?1:0),"R1 timeout or quick reply "+change+"="+calls[0]);
        }
        android.os.SystemProperties.set("persist.danpung.delete.aa","");
        com.hkmc.userprofile.UserProfileManager.type=0;
        ctx.dipoService=dipo;
        check(staleDelete.length()==0,"R1 stale delete calls"+staleDelete);

        // C2-05 (1) REPRO-3: T1 BIND_IN_FLIGHT on bA, T2 waits on bA, ServiceManager swaps to bB,
        // T3 enters BIND_IN_FLIGHT on bB, T1 finishes on bA & calls notifyAll() while T3 is STILL BIND_IN_FLIGHT on bB
        // -> T2 MUST wait for T3 to confirm bB and return true (not premature false)!
        ServiceManager.reset();
        IPPManager.Stub.reset();
        instField.set(null, null);
        dipo.active = true;
        final FakeBinder cbA = new FakeBinder();
        final int[] cAddA = {0}, cDelA = {0};
        final CountDownLatch enterA = new CountDownLatch(1), relA = new CountDownLatch(1);
        final IPPManager cmA = makeFullDeletePp(cbA, A, cAddA, cDelA, null, enterA, relA);
        ServiceManager.setService("phoneprojection", cbA);
        IPPManager.Stub.map.put(cbA, cmA);
        // Create instance cleanly using initial dummy binder first
        FakeBinder initB = new FakeBinder();
        IPPManager initM = makeDeletePp(initB, A, new int[]{0}, null, null, false);
        ServiceManager.setService("phoneprojection", initB);
        IPPManager.Stub.map.put(initB, initM);
        check(DanpungProjectionDelete.maybeDelete(ctx, aw, A), "C2-05 init instance");
        final Object delInst = instField.get(null);
        ServiceManager.setService("phoneprojection", cbA);
        IPPManager.Stub.map.put(cbA, cmA);

        final FakeBinder cbB = new FakeBinder();
        final int[] cAddB = {0}, cDelB = {0};
        final CountDownLatch enterB = new CountDownLatch(1), relB = new CountDownLatch(1);
        final IPPManager cmB = makeFullDeletePp(cbB, A, cAddB, cDelB, null, enterB, relB);
        final AtomicBoolean rT2 = new AtomicBoolean(false);
        final AtomicBoolean rT3 = new AtomicBoolean(false);
        Thread ct1 = new Thread(new Runnable() {
            public void run() { try { reg2.invoke(delInst, cbA, cmA); } catch (Exception e) { throw new RuntimeException(e); } }
        });
        Thread ct2 = new Thread(new Runnable() {
            public void run() { try { rT2.set(Boolean.TRUE.equals(reg2.invoke(delInst, cbA, cmA))); } catch (Exception e) { throw new RuntimeException(e); } }
        });
        Thread ct3 = new Thread(new Runnable() {
            public void run() { try { rT3.set(Boolean.TRUE.equals(reg2.invoke(delInst, cbB, cmB))); } catch (Exception e) { throw new RuntimeException(e); } }
        });
        ct1.start();
        check(enterA.await(5, TimeUnit.SECONDS), "C2-05 ct1 entered bA");
        ct2.start();
        Thread.sleep(40); // ct2 waiting in wait(200L) on cbA
        ServiceManager.setService("phoneprojection", cbB);
        IPPManager.Stub.map.put(cbB, cmB);
        ct3.start();
        check(enterB.await(5, TimeUnit.SECONDS), "C2-05 ct3 entered BIND_IN_FLIGHT on cbB");
        relA.countDown(); // ct1 finishes & notifies ct2 while ct3 is STILL BIND_IN_FLIGHT on cbB!
        Thread.sleep(50);
        relB.countDown(); // ct3 confirms cbB!
        ct1.join(5000);
        ct2.join(5000);
        ct3.join(5000);
        check(rT2.get() && rT3.get(), "C2-05 REPRO-3 both ct2 and ct3 confirmed on bB: t2=" + rT2.get() + " t3=" + rT3.get());
        check(cAddA[0] == 1 && cAddB[0] == 1, "C2-05 REPRO-3 1x add on each binder: a=" + cAddA[0] + " b=" + cAddB[0]);
    }

    static IPPManager makeFullDeletePp(final IBinder binder, final String addr, final int[] addCount, final int[] delCount,
            final IWLDeviceListener[] captured, final CountDownLatch entered, final CountDownLatch release) {
        return new IPPManager() {
            public IBinder asBinder() { return binder; }
            public void addPPActionListener(android.phoneprojection.IPPActionListener l) { }
            public void addWLDeviceInfoListener(IWLDeviceListener l) throws Exception {
                addCount[0]++;
                if (captured != null) captured[0] = l;
                if (entered != null) entered.countDown();
                if (release != null) release.await(5, TimeUnit.SECONDS);
            }
            public WLDeviceInfo getWLDeviceInfo(String a, String s, int u) {
                return new WLDeviceInfo(addr, "Phone", "02:00:00:00:00:01", "ID-A", u, 1, 1, false, true, true);
            }
            public void requestWLDeviceInfoAdd(WLDeviceInfo i) { }
            public void requestWLDeviceReadyStatusUpdate(WLDeviceInfo i, int r) { }
            public void requestWLDeviceConnectStatusUpdate(WLDeviceInfo i, int s) { }
            public String getCPConnectedBTAddress() { return addr; }
            public String getAAConnectedBTAddress() { return ""; }
            public int getWLDeviceTransferType(String a, String s) { return 1; }
            public boolean isCPAutoConnectionAvailableDevice(String a) { return true; }
            public boolean onWLDeviceDeleteDB(String a, String s, int u) { delCount[0]++; return true; }
        };
    }

    static IPPManager makeDeletePp(final IBinder binder, final String addr, final int[] addCount,
            final CountDownLatch entered, final CountDownLatch release, final boolean failAdd) {
        return new IPPManager() {
            public IBinder asBinder() { return binder; }
            public void addPPActionListener(android.phoneprojection.IPPActionListener l) { }
            public void addWLDeviceInfoListener(IWLDeviceListener l) throws Exception {
                addCount[0]++;
                if (entered != null) entered.countDown();
                if (release != null) release.await(5, TimeUnit.SECONDS);
                if (failAdd) throw new RemoteException("simulated add failure");
            }
            public WLDeviceInfo getWLDeviceInfo(String a, String s, int u) {
                return new WLDeviceInfo(addr, "Phone", "02:00:00:00:00:01", "ID-A", u, 1, 1, false, true, true);
            }
            public void requestWLDeviceInfoAdd(WLDeviceInfo i) { }
            public void requestWLDeviceReadyStatusUpdate(WLDeviceInfo i, int r) { }
            public void requestWLDeviceConnectStatusUpdate(WLDeviceInfo i, int s) { }
            public String getCPConnectedBTAddress() { return addr; }
            public String getAAConnectedBTAddress() { return ""; }
            public int getWLDeviceTransferType(String a, String s) { return 1; }
            public boolean isCPAutoConnectionAvailableDevice(String a) { return true; }
            public boolean onWLDeviceDeleteDB(String a, String s, int u) { return true; }
        };
    }
}
""",
}

# Exercise the real resolution path. Only the Android video sample is supplied by the host.
STUBS["kr/danpung/cpc/CpAppearance.java"] = APPEARANCE_SRC.read_text(encoding="utf-8")
STUBS["kr/danpung/cpc/CarPlayPolicy.java"] = """package kr.danpung.cpc;
public final class CarPlayPolicy {
    public static int edges;
    public static void refreshAppearance() { edges++; }
    public static void kickUiSync() { }
}
"""

TEST_MAIN_JAVA = """\
package com.ev6.cpwl;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.dipo.DiPOManager;
import android.os.FakeBinder;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemProperties;
import android.phoneprojection.IPPActionListener;
import android.phoneprojection.IPPManager;
import android.phoneprojection.IWLDeviceListener;
import android.phoneprojection.WLDeviceInfo;
import com.daudio.app.dipo.service.DipoService;
import com.daudio.app.dipo.telechips.CarPlayReturn;
import com.daudio.app.dipo.telechips.CarPlayService;
import com.hkmc.Feature;
import com.hkmc.userprofile.UserProfileManager;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import kr.danpung.cpc.DanpungClimate;
import kr.danpung.cpc.DanpungTheme;

public final class OwnerRegressionSuite {
    static final String A = "AA:BB:CC:DD:EE:01";
    static final String B = "AA:BB:CC:DD:EE:02";
    static final String C = "AA:BB:CC:DD:EE:03";
    static final String X = "AA:BB:CC:DD:EE:04";
    static final String IDA = "SERIAL-A";
    static final String IDB = "SERIAL-B";
    static final String IDC = "SERIAL-C";
    static final String IDX = "SERIAL-X";

    static CarPlayService cp;
    static DiPOManager dipo;
    static FakePp pp;
    static FakeBinder ppBinder;

    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
    }

    static String tag(String addr) {
        if (A.equals(addr)) return "A";
        if (B.equals(addr)) return "B";
        if (C.equals(addr)) return "C";
        return addr;
    }

    static final class FakePp implements IPPManager {
        final IBinder binder;
        final HashMap<String, WLDeviceInfo> rows = new HashMap<String, WLDeviceInfo>();
        final List<String> events = new ArrayList<String>();
        final List<String> added = new ArrayList<String>();
        String cpConnected = "";
        boolean supportGetCpConnected = true;
        int addListenerCalls, readyCalls, status3Calls, status4Calls;
        boolean failAddListener, failNextReady, failNextStatus3, acceptBeforeFailStatus3;
        boolean failNextStatus4, acceptBeforeFailStatus4, failAllStatus4;
        CountDownLatch addEntered, addRelease;
        Runnable onGetInfo, onStatus4BeforeFail, onRemoteQuery, onReady, onRegister;

        FakePp(IBinder binder) { this.binder = binder; }
        String rowKey(String addr, int user) { return user + ":" + addr; }
        void putRow(String addr, String serial, int user, boolean onOff) {
            rows.put(rowKey(addr, user), new WLDeviceInfo(addr, tag(addr), "02:00:00:00:00:01", serial,
                    user, 1, 1, false, onOff, true));
        }
        @Override public IBinder asBinder() { return binder; }
        @Override public void addPPActionListener(IPPActionListener l) throws Exception {
            addListenerCalls++;
            if (onRegister != null) { Runnable r = onRegister; onRegister = null; r.run(); }
            if (addEntered != null) addEntered.countDown();
            if (addRelease != null) addRelease.await(5, TimeUnit.SECONDS);
            if (failAddListener) throw new RemoteException("add listener failed");
        }
        @Override public void addWLDeviceInfoListener(IWLDeviceListener l) { }
        @Override public WLDeviceInfo getWLDeviceInfo(String address, String serial, int user) {
            if (onGetInfo != null) { Runnable r = onGetInfo; onGetInfo = null; r.run(); }
            return rows.get(rowKey(address, user));
        }
        @Override public void requestWLDeviceInfoAdd(WLDeviceInfo info) {
            String k = rowKey(info.getWLDevBtAddr(), info.getWLDevUserType());
            rows.put(k, info);
            added.add(tag(info.getWLDevBtAddr()) + "/" + info.getWLDevUserType());
        }
        @Override public void requestWLDeviceReadyStatusUpdate(WLDeviceInfo info, int ready) throws Exception {
            readyCalls++;
            if (onReady!=null) {Runnable h=onReady;onReady=null;h.run();}
            if (failNextReady) {
                failNextReady = false;
                throw new RemoteException("ready failed");
            }
        }
        @Override public void requestWLDeviceConnectStatusUpdate(WLDeviceInfo info, int state) throws Exception {
            String ev = tag(info.getWLDevBtAddr()) + "/" + info.getWLDevUserType() + "=" + state;
            if (state == 3) {
                status3Calls++;
                if (failNextStatus3) {
                    failNextStatus3 = false;
                    if (acceptBeforeFailStatus3) {
                        acceptBeforeFailStatus3 = false;
                        cpConnected = info.getWLDevBtAddr();
                        events.add(ev);
                    }
                    throw new RemoteException("status 3 failed");
                }
                cpConnected = info.getWLDevBtAddr();
                events.add(ev);
            } else if (state == 4) {
                status4Calls++;
                if (onStatus4BeforeFail != null) { Runnable r = onStatus4BeforeFail; onStatus4BeforeFail = null; r.run(); }
                if (failAllStatus4) throw new RemoteException("status 4 permanent fail");
                if (failNextStatus4) {
                    failNextStatus4 = false;
                    if (acceptBeforeFailStatus4) {
                        acceptBeforeFailStatus4 = false;
                        if (info.getWLDevBtAddr().equalsIgnoreCase(cpConnected)) cpConnected = "";
                        events.add(ev);
                    }
                    throw new RemoteException("status 4 failed");
                }
                if (info.getWLDevBtAddr().equalsIgnoreCase(cpConnected)) cpConnected = "";
                events.add(ev);
            }
        }
        @Override public String getCPConnectedBTAddress() throws Exception {
            if (onRemoteQuery != null) { Runnable hook = onRemoteQuery; onRemoteQuery = null; hook.run(); }
            if (!supportGetCpConnected) throw new UnsupportedOperationException();
            return cpConnected;
        }
        @Override public String getAAConnectedBTAddress() { return ""; }
        @Override public int getWLDeviceTransferType(String a, String s) { return 1; }
        @Override public boolean isCPAutoConnectionAvailableDevice(String a) { return true; }
        @Override public boolean onWLDeviceDeleteDB(String a, String s, int u) { return true; }
    }

    static void reset(boolean themeOn) {
        Handler.nowMs = 0L;
        DanpungProjectionOwner.testMonoNs = 1000000000L;
        SystemProperties.reset();
        ServiceManager.reset();
        IPPManager.Stub.reset();
        BluetoothAdapter.instance.reset();
        Bridge.reset();
        DipoService.reset();
        DanpungClimate.reset();
        DanpungTheme.reset(themeOn);
        Feature.profiles = true;
        UserProfileManager.type = 0;

        DanpungProjectionOwner.current = null;
        DanpungProjectionOwner.aaStatusOverride = 0;
        DanpungProjectionOwner.BtRetention.wirelessEndNs = -1L;
        DanpungProjectionOwner.btAttachPending = false;
        synchronized (DanpungProjectionOwner.actions) {
            DanpungProjectionOwner.actions.manager = null;
            DanpungProjectionOwner.actions.boundBinder = null;
            DanpungProjectionOwner.actions.bindGen = 0L;
            DanpungProjectionOwner.actions.bindState = DanpungProjectionOwner.BIND_NONE;
            DanpungProjectionOwner.actions.inFlightThread = null;
            DanpungProjectionOwner.actions.deathRecipient = null;
        }

        ppBinder = new FakeBinder();
        pp = new FakePp(ppBinder);
        ServiceManager.setService("phoneprojection", ppBinder);
        IPPManager.Stub.map.put(ppBinder, pp);
        pp.putRow(A, IDA, 0, true);
        pp.putRow(B, IDB, 0, true);
        pp.putRow(C, IDC, 0, true);

        cp = new CarPlayService();
        dipo = new DiPOManager();
        cp.dipoService = dipo;
        DanpungProjectionOwner.attach(cp);
        drain();
    }

    static void drain() { Bridge.sHandler.drainDue(); }
    static void advance(long ms) {
        if (DanpungProjectionOwner.testMonoNs >= 0L) DanpungProjectionOwner.testMonoNs += ms * 1000000L;
        Bridge.sHandler.advance(ms);
    }
    static DanpungProjectionOwner owner() { return DanpungProjectionOwner.current; }
    static int[] endState() {
        try {
            java.lang.reflect.Field key=DanpungProjectionOwner.class.getDeclaredField("ending");
            key.setAccessible(true);
            return (int[])key.get(owner());
        } catch(Exception missing) { throw new AssertionError(missing); }
    }
    static boolean recheckArmed() { return (endState()[0]&16)!=0; }
    static long recheckGeneration() {
        if(!recheckArmed())return -1L;
        for (Handler.Entry pending : Bridge.sHandler.queue) {
            if (!(pending.task instanceof DanpungProjectionOwner.Work)) continue;
            DanpungProjectionOwner.Work w=(DanpungProjectionOwner.Work)pending.task;
            if (w.operation==DanpungProjectionOwner.OP_RECHECK_FINALIZE &&
                    w.owner==owner() && w.receipt==endState()) return w.generation;
        }
        throw new AssertionError("armed recheck lost its handler receipt");
    }

    static void publishSession(String addr, String serial) {
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(addr);
        DanpungProjectionOwner.details(cp, serial, "02:00:00:00:00:01", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
    }

    static int countEvent(String target) {
        int n = 0;
        for (String e : pp.events) if (target.equals(e)) n++;
        return n;
    }

    static void testIdleKey() {
        reset(false);
        publishSession(A, IDA);
        DipoService ds = DipoService.at;
        ds.dY = ds.fI = ds.gi = new DipoService.KeyMode();
        check(!DanpungProjectionOwner.openIdlePhone(cp,0,0),"idle down is observed");
        check(DanpungProjectionOwner.openIdlePhone(cp,1,0) && cp.openedApps.size()==1,"idle release");
        check(!DanpungProjectionOwner.openIdlePhone(cp,1,0),"consumed press");
        DanpungProjectionOwner.openIdlePhone(cp,0,0);
        ds.gi.afterRead=new Runnable() { public void run() { owner().generation++; } };
        boolean stale=DanpungProjectionOwner.openIdlePhone(cp,1,0);
        check(!stale && cp.openedApps.size()==1,"call released during generation change, opens="+cp.openedApps.size());
        ds.gi.afterRead=null;
        dipo.mode.phone=1;
        DanpungProjectionOwner.openIdlePhone(cp,0,0);
        dipo.mode.phone=0;
        check(!DanpungProjectionOwner.openIdlePhone(cp,1,0),"not idle on down");
        for(int flag:new int[]{0x20,0x80,0x100}) {
            DanpungProjectionOwner.openIdlePhone(cp,0,0);
            check(!DanpungProjectionOwner.openIdlePhone(cp,1,flag),"flagged input");
            check(!DanpungProjectionOwner.openIdlePhone(cp,1,0),"cannot revive a rejected input");
        }
        DanpungProjectionOwner.openIdlePhone(cp,0,0);
        DanpungProjectionOwner.testMonoNs+=499999999L;
        check(DanpungProjectionOwner.openIdlePhone(cp,1,0),"short press at 499999999ns");
        DanpungProjectionOwner.openIdlePhone(cp,0,0);
        DanpungProjectionOwner.testMonoNs+=500000000L;
        check(!DanpungProjectionOwner.openIdlePhone(cp,1,0),"long press at 500ms");
        DanpungProjectionOwner.openIdlePhone(cp,0,0);
        ds.gi.afterRead=new Runnable() {
            public void run() { DanpungProjectionOwner.testMonoNs+=500000000L; }
        };
        check(!DanpungProjectionOwner.openIdlePhone(cp,1,0),"expired during BT read");
        ds.gi.afterRead=null;
        for(final int fault:new int[]{1,2,3,4}) {
            final Object headset=ds.gi.dw;
            DanpungProjectionOwner.openIdlePhone(cp,0,0);
            ds.gi.afterRead=new Runnable() {
                public void run() {
                    if(fault==1)dipo.mode.phone=1;
                    if(fault==2)ds.gD=true;
                    if(fault==3)ds.gi.dw=null;
                    if(fault==4)ds.hK=true;
                }
            };
            check(!DanpungProjectionOwner.openIdlePhone(cp,1,0),"late phone mode change "+fault);
            ds.gi.afterRead=null;
            ds.gD=ds.hK=false;ds.gi.dw=headset;dipo.mode.phone=0;
        }
        check(cp.openedApps.size()==2,"only two accepted short presses");
        System.out.println("PASS idle phone key");
    }

    // ==================== #1: Active vs retiring generations ====================
    static void test01_handoverGenerations() {
        for (boolean themeOn : new boolean[]{true, false}) {
            // 1a. A finishes first at +50ms AND at +5000ms (>2s)
            for (long lateMs : new long[]{50L, 5000L}) {
                reset(themeOn);
                publishSession(A, IDA);
                check(pp.events.equals(Arrays.asList("A/0=3")), "#1 A published theme=" + themeOn);

                DanpungProjectionOwner.created(cp);
                DanpungProjectionOwner.handshake(B);
                DanpungProjectionOwner.details(cp, IDB, "02:00:00:00:00:02", "Phone", null);
                DanpungProjectionOwner.started(cp, 1);
                advance(lateMs);
                // Late A finalize arrives (>2s when lateMs=5000)
                DanpungProjectionOwner.finalized(cp, 1);
                check(DanpungProjectionOwner.labAttached(cp), "map registration follows the active wireless session");
                dipo.active = true;
                DanpungProjectionOwner.status(cp, 1);
                drain();

                check(owner().status3Confirmed() && !owner().has(DanpungProjectionOwner.FINALIZED) && owner().has(DanpungProjectionOwner.STARTED),
                        "#1 B stays alive theme=" + themeOn + " lateMs=" + lateMs);
                check(countEvent("B/0=3") == 1, "#1 B=3 exactly 1x: " + pp.events);
                check(countEvent("A/0=4") == 1, "#1 A=4 exactly 1x: " + pp.events);
                check(countEvent("B/0=4") == 0, "#1 B=4 0x while live: " + pp.events);

                // Duplicate late A finalize while B is live -> recheck live evidence, keep B live!
                DanpungProjectionOwner.finalized(cp, 1);
                drain();
                check(!owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 0, "#1 dup A finalize spares live B");
                check(DanpungProjectionOwner.labAttached(cp), "map registration follows the active wireless session");

                // Real passive end of B (with B controller removal inside the 3s overlap window)
                DanpungProjectionOwner.controllerRemoved(cp, IDB);
                DanpungProjectionOwner.finalized(cp, 1);
                dipo.active = false;
                DanpungProjectionOwner.status(cp, 0);
                drain();
                check(countEvent("B/0=4") == 1, "#1 real B end posts B=4 1x: " + pp.events);
                check(!DanpungProjectionOwner.labAttached(cp), "map registration follows the active wireless session");

                // Duplicate B finalize after B already ended -> still max 1x
                DanpungProjectionOwner.finalized(cp, 1);
                drain();
                check(countEvent("B/0=4") == 1, "#1 dup B finalize stays 1x");
            }

            // 1b. B explicit stop FIRST, then late A finalize SECOND
            reset(themeOn);
            publishSession(A, IDA);
            publishSession(B, IDB);
            check(countEvent("B/0=3") == 1, "#1b B published");
            DanpungProjectionOwner.actions.disconnectPP(1, B, IDB, 1);
            drain();
            check(cp.disconnects == 1, "#1b B disconnect sent");
            DanpungProjectionOwner.finalized(cp, 1); // B ends first
            dipo.active = false;
            DanpungProjectionOwner.status(cp, 0);
            drain();
            check(countEvent("B/0=4") == 1, "#1b B=4 1x before A late finalize: " + pp.events);
            DanpungProjectionOwner.finalized(cp, 1); // A late finalize second
            drain();
            check(countEvent("A/0=4") == 1 && countEvent("B/0=4") == 1 && countEvent("B/0=3") == 1,
                    "#1b explicit B first + late A: " + pp.events);

            // 1c. B passive end FIRST, then late A finalize SECOND (status(0) before AND after 2nd finalize)
            for (boolean statusBeforeSecond : new boolean[]{true, false}) {
                reset(themeOn);
                publishSession(A, IDA);
                publishSession(B, IDB);
                DanpungProjectionOwner.controllerRemoved(cp, IDB);
                DanpungProjectionOwner.finalized(cp, 1); // 1st finalize (B passive)
                if (statusBeforeSecond) {
                    dipo.active = false;
                    DanpungProjectionOwner.status(cp, 0);
                    drain();
                }
                DanpungProjectionOwner.finalized(cp, 1); // 2nd finalize (A late)
                if (!statusBeforeSecond) {
                    dipo.active = false;
                    DanpungProjectionOwner.status(cp, 0);
                }
                drain();
                check(countEvent("B/0=3") == 1 && countEvent("A/0=4") == 1 && countEvent("B/0=4") == 1,
                        "#1c passive B first (" + statusBeforeSecond + "): " + pp.events);
            }

            // 1d. Unpublished A replaced by B -> A posts 0 status=4, B posts 1 status=3
            reset(themeOn);
            DanpungProjectionOwner.created(cp);
            publishSession(B, IDB);
            DanpungProjectionOwner.finalized(cp, 1); // unpublished A ends
            drain();
            check(countEvent("A/0=4") == 0 && countEvent("B/0=3") == 1 && !owner().has(DanpungProjectionOwner.FINALIZED),
                    "#1d unpublished A posts 0 status=4: " + pp.events);
        }
        System.out.println("PASS test01_handoverGenerations");
    }

    // ==================== #2 + Delete: Binder-scoped registration ====================
    static void test02_binderBindingOwnerAndDelete() throws Exception {
        reset(true);
        check(pp.addListenerCalls == 1 && owner().manager == pp, "#2 initial A registered 1x");
        FakeBinder bA = ppBinder;
        FakePp mA = pp;

        // Same live A -> 0 duplicates
        check(owner().register(), "#2 same live A returns true");
        check(mA.addListenerCalls == 1, "#2 same live A 0 duplicates");

        // Replace A with B -> concurrent calls on live B register 1x total
        FakeBinder bB = new FakeBinder();
        FakePp mB = new FakePp(bB);
        mB.addEntered = new CountDownLatch(1);
        mB.addRelease = new CountDownLatch(1);
        ServiceManager.setService("phoneprojection", bB);
        IPPManager.Stub.map.put(bB, mB);

        final AtomicBoolean r1 = new AtomicBoolean(false);
        final AtomicBoolean r2 = new AtomicBoolean(false);
        Thread t1 = new Thread(new Runnable() {
            public void run() {
                try { r1.set(owner().register()); } catch (Exception e) { throw new RuntimeException(e); }
            }
        });
        Thread t2 = new Thread(new Runnable() {
            public void run() {
                try { r2.set(owner().register()); } catch (Exception e) { throw new RuntimeException(e); }
            }
        });
        t1.start();
        check(mB.addEntered.await(5, TimeUnit.SECONDS), "#2 t1 entered addPPActionListener");
        t2.start();
        Thread.sleep(50);
        mB.addRelease.countDown();
        t1.join(5000);
        t2.join(5000);
        check(r1.get() && r2.get(), "#2 both concurrent threads succeeded");
        check(mB.addListenerCalls == 1, "#2 B registered exactly 1x concurrently: " + mB.addListenerCalls);
        check(owner().manager == mB, "#2 owner points to B");
        check(cp.registerReceiverCalls == 1, "#2 BondReceiver registered 1x concurrently");
        check(bA.unlinkCalls >= 1, "#2 old A death unlinked");

        // Late binderDied on A after B is bound -> B untouched!
        bA.die();
        check(owner().register(), "#2 B stays confirmed after late A death");
        check(mB.addListenerCalls == 1, "#2 late A death causes 0 B re-registrations");

        // Dead binder C before registration (linkToDeath throws RemoteException) -> 0 add calls
        FakeBinder bDead = new FakeBinder();
        bDead.failLinkToDeath = true;
        FakePp mDead = new FakePp(bDead);
        ServiceManager.setService("phoneprojection", bDead);
        IPPManager.Stub.map.put(bDead, mDead);
        check(!owner().register(), "#2 dead binder returns false");
        check(mDead.addListenerCalls == 0, "#2 dead binder 0 add calls");

        // Exception while binder D is still alive -> BIND_UNKNOWN -> 0 duplicate add on live D
        FakeBinder bD = new FakeBinder();
        FakePp mD = new FakePp(bD);
        mD.failAddListener = true;
        ServiceManager.setService("phoneprojection", bD);
        IPPManager.Stub.map.put(bD, mD);
        boolean threw = false;
        try { owner().register(); } catch (RemoteException e) { threw = true; }
        check(threw && mD.addListenerCalls == 1, "#2 D first add threw");
        check(!owner().register(), "#2 BIND_UNKNOWN returns false without retry on live D");
        check(mD.addListenerCalls == 1, "#2 BIND_UNKNOWN 0 duplicate adds on live D");
        // Recovery when D dies and E replaces D
        bD.die();
        FakeBinder bE = new FakeBinder();
        FakePp mE = new FakePp(bE);
        ServiceManager.setService("phoneprojection", bE);
        IPPManager.Stub.map.put(bE, mE);
        check(owner().register() && mE.addListenerCalls == 1, "#2 E recovers cleanly");

        // Host stub compatibility: manager.asBinder() == null + proxy IBinder returning null for isBinderAlive()
        IBinder nullProxy = (IBinder) Proxy.newProxyInstance(
                OwnerRegressionSuite.class.getClassLoader(),
                new Class<?>[]{IBinder.class},
                (p, m, args) -> null);
        FakePp mHostStub = new FakePp(null);
        ServiceManager.setService("phoneprojection", nullProxy);
        IPPManager.Stub.map.put(nullProxy, mHostStub);
        check(owner().register() && mHostStub.addListenerCalls == 1, "#2 host stub proxy registers 1x");
        check(owner().register() && mHostStub.addListenerCalls == 1, "#2 host stub proxy 0 duplicates");

        // DanpungProjectionDelete full binder binding matrix
        DeleteTestHelper.runDeleteBinderTests();
        reset(false);
        Bridge.sHandler.rejectPost=true;
        owner().stop();
        check(cp.unregisterReceiverCalls==1, "teardown lost its receiver when post was refused");

        reset(false);
        final boolean[] attached={false};
        CarPlayService raced=new CarPlayService() {
            @Override public android.content.Intent registerReceiver(android.content.BroadcastReceiver b,
                    android.content.IntentFilter f) {
                owner().stop();
                drain();
                android.content.Intent sticky = super.registerReceiver(b,f);
                attached[0]=true;
                return sticky;
            }
            public void unregisterReceiver(android.content.BroadcastReceiver b) {
                if(attached[0]) {
                    attached[0]=false;
                    super.unregisterReceiver(b);
                }
            }
        };
        DanpungProjectionOwner.attach(raced);
        drain();
        check(raced.registerReceiverCalls==1 && raced.unregisterReceiverCalls==1 && !attached[0],
                "a late registerReceiver survived teardown");
        System.out.println("PASS test02_binderBindingOwnerAndDelete");
    }

    // ==================== #5: Attempt-scoped selection & early SPP ====================
    static void test05_attemptLifecycleAndEarlySpp() {
        // 5a. Early SPP buffered while verification in flight, replayed 1x upon approval
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        check(!DanpungProjectionOwner.allowAuto(A), "#5 unsolicited blocked during AA");
        Bridge.sBtcm.sppUp.add(A);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1); // queued, not yet verified
        // Early SPP arrives during ATTEMPT_VERIFYING
        check(!DanpungProjectionOwner.allowAuto(A), "#5 early SPP buffered (not attached while verifying)");
        check(Bridge.sppAttachedCount == 0, "#5 0 attaches while verifying");
        drain(); // verification approves A -> replays early SPP 1x
        check(Bridge.sppUps.size() == 1 && A.equals(Bridge.sppUps.get(0)), "#5 early SPP replayed 1x: " + Bridge.sppUps);
        check(Bridge.sppAttachedCount == 1, "#5 early SPP attached 1x after approval");
        check(DanpungProjectionOwner.allowAuto(A), "#5 approved A allowed");

        // 5b. Learned peer fallback path replays early SPP 1x when connectCarPlay returns ERROR and SPP is live
        reset(true);
        publishSession(A, IDA); // learns A
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        DanpungProjectionOwner.aaStatusOverride = 6;
        cp.connectResult = CarPlayReturn.ERROR;
        Bridge.sBtcm.sppUp.add(A);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        check(!DanpungProjectionOwner.allowAuto(A), "#5b early SPP buffered for learned A");
        drain();
        check(Bridge.sppUps.size() == 1 && Bridge.sppAttachedCount == 1,
                "#5b learned fallback replayed early SPP 1x: ups=" + Bridge.sppUps + " att=" + Bridge.sppAttachedCount);

        // 5c. Rejection (missing DB row) revokes authority immediately and after 60s
        reset(true);
        pp.rows.clear();
        DanpungProjectionOwner.aaStatusOverride = 6;
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        check(!DanpungProjectionOwner.allowAuto(A), "#5c buffered before rejection");
        drain();
        check(owner().connectRequest == null && owner().explicitConnect == null, "#5c rejected attempt cleared");
        check(!DanpungProjectionOwner.allowAuto(A), "#5c rejected A blocked immediately");
        advance(60000);
        check(!DanpungProjectionOwner.allowAuto(A), "#5c rejected A blocked at +60s");

        // 5d. Rejection by queue refusal (worker.post returns false) revokes immediately
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        Bridge.sHandler.rejectPost = true;
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        Bridge.sHandler.rejectPost = false;
        check(owner().pendingAttempt == null && owner().connectRequest == null, "#5d queue refusal revoked");
        check(!DanpungProjectionOwner.allowAuto(A), "#5d 0 attach after queue refusal");

        // 5e. Rejection by WLDOnOff=false does NOT disturb newer connectPP(B)
        reset(true);
        pp.putRow(A, IDA, 0, false); // A disabled
        DanpungProjectionOwner.aaStatusOverride = 6;
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        check(owner().explicitConnect != null && B.equals(owner().explicitConnect.address),
                "#5e rejected A never disturbed newer B");
        check(!DanpungProjectionOwner.allowAuto(A) && DanpungProjectionOwner.allowAuto(B),
                "#5e A blocked, B allowed");
        System.out.println("PASS test05_attemptLifecycleAndEarlySpp");
    }

    // ==================== #6: CarPlay initial autoplay window ====================
    static class FakeAutoOps implements DanpungProjectionOwner.AutoCarPlayOps, DanpungProjectionOwner.ScreenOps {
        DanpungProjectionOwner.ScreenSample sample;
        public DanpungProjectionOwner.ScreenSample video(long gen) {return sample;}
        public boolean videoSafe(Object svc,boolean stopped) {return !rearView && !videoStopped;}
        public Handler commandHandler(CarPlayService cp) {return clock;}
        public boolean videoCommand(DanpungProjectionOwner.ScreenTask task,int command) {return false;}
        final Handler clock = new Handler();
        boolean activated = true, tearingDown, powerOff, screenOn = true, rearView, videoStopped;
        int phoneCall, callStatus, screen = 1, mainAudio = 2;
        int vehicleMode = 115, focusCalls;
        boolean foreground = true;
        String vehicleScreen = "stock.home";
        boolean siri, vui, soundSettings, musicPlaying, focusGranted = true;
        int playCalls, mainAudioCalls, enterCalls;
        public String prop(String k) { return "1"; }
        public boolean postDelayed(Runnable t, long ms) { return clock.postDelayed(t, ms); }
        public boolean isActivated(Object s) { return activated; }
        public boolean isTearingDown() { return tearingDown; }
        public boolean isPowerOff(Object s) { return powerOff; }
        public boolean isScreenOn(Object s) { return screenOn; }
        public boolean isRearViewOn(Object s) { return rearView; }
        public int getPhoneCall(Object s) { return phoneCall; }
        public int getCallStatus(Object s) { return callStatus; }
        public boolean isSiri(Object s) { return siri; }
        public boolean isVuiActive(Object s) { return vui; }
        public boolean isSoundSettingsFocused(Object s) { return soundSettings; }
        public int getScreen(Object s) { return screen; }
        public int getMainAudio(Object s) { return mainAudio; }
        public String foregroundActivity(Object s) {
            return foreground ? DanpungProjectionOwner.DIPO_ACTIVITY : vehicleScreen;
        }
        public int vehicleAudioMode(Object s) { return vehicleMode; }
        public boolean isMusicPlaying(Object s) { return musicPlaying; }
        public void startDipoActivity(Object s, int m) { enterCalls++; }
        public boolean acquireAudioFocusAndMicom(Object s) { focusCalls++; return focusGranted; }
        public void requestMainAudio(Object s) { mainAudioCalls++; mainAudio = 1; }
        public void playExplicit(Object s) { playCalls++; musicPlaying = true; }
        public void log(String m) { }
    }

    static void resumeDipoActivity() {
        cp.app.listener.onActivityResumed(new com.daudio.app.dipo.ui.DipoActivity());
        ((DanpungProjectionOwner.PanelLifecycle)cp.app.listener).main.drainDue();
    }

    static void testMusicPanelOwnership() {
        reset(false);
        Bridge.sCpWireless=true;
        publishSession(A, IDA);
        final int[] videoEvent = {0};
        FakeAutoOps ops=new FakeAutoOps() {
            public DanpungProjectionOwner.ScreenSample video(long gen) {
                if (videoEvent[0]==1) phoneCall=1;
                if (videoEvent[0]==2) rearView=true;
                if (videoEvent[0]==3) foreground=false;
                if (videoEvent[0]==4) vehicleMode=2;
                return sample;
            }
        };
        DanpungProjectionOwner.AutoCarPlay.useOps(ops);
        Object svc=new Object();
        ops.mainAudio=1;
        ops.musicPlaying=true;
        ops.sample=new DanpungProjectionOwner.ScreenSample(1,1,3);
        owner().bindScreenLocked(ops.sample);
        DanpungProjectionOwner.cpAutoActivated(svc,1);
        check(DanpungProjectionOwner.allowMusicPanel(),"live DiPO music");
        check(DanpungProjectionOwner.volumeGate()==0,"gauge on the screen");
        for(int event=1; event<=4; event++) {
            videoEvent[0]=event;
            check(!DanpungProjectionOwner.allowMusicPanel(),"video sample raced audio gate "+event);
            ops.phoneCall=0;ops.rearView=false;ops.foreground=true;ops.vehicleMode=115;
            check(DanpungProjectionOwner.volumeGate()==new int[]{0,4,5,2,0}[event],"video sample raced panel "+event);
            ops.phoneCall=0;ops.rearView=false;ops.foreground=true;ops.vehicleMode=115;
        }
        videoEvent[0]=0;
        java.util.Map<String,Integer> gates=new java.util.HashMap<String,Integer>();
        for(String s : ("background=2 screen=2 no-frame=3 old-offer=3 audio=0 radio=0 power=6 off=6 camera=5 call=4 status=4 "
                +"siri=7 voice=7 settings=8 teardown=8 aa=2 paused=2").split(" "))
            gates.put(s.split("=")[0],Integer.valueOf(s.split("=")[1]));
        for(String reason : new String[]{"background","screen","no-frame","old-offer","audio","radio","power","off",
                "camera","call","status","siri","voice","settings","teardown","aa","paused"}) {
            ops.foreground=!"background".equals(reason);
            ops.screen="screen".equals(reason)?2:1;
            ops.sample=new DanpungProjectionOwner.ScreenSample("old-offer".equals(reason)?2:1,1,
                    "no-frame".equals(reason)?1:3);
            ops.mainAudio="audio".equals(reason)?2:1;
            ops.vehicleMode="radio".equals(reason)?2:115;
            ops.powerOff="power".equals(reason);
            ops.screenOn=!"off".equals(reason);
            ops.rearView="camera".equals(reason);
            ops.phoneCall="call".equals(reason)?1:0;
            ops.callStatus="status".equals(reason)?1:0;
            ops.siri="siri".equals(reason);
            ops.vui="voice".equals(reason);
            ops.soundSettings="settings".equals(reason);
            ops.tearingDown="teardown".equals(reason);
            DanpungProjectionOwner.aaStatusOverride="aa".equals(reason)?6:0;
            if("paused".equals(reason))DanpungProjectionOwner.screenPaused();
            check(!DanpungProjectionOwner.allowMusicPanel(),"OEM panel needed for "+reason);
            check(DanpungProjectionOwner.volumeGate()==gates.get(reason),"gauge verdict for "+reason);
        }
        check(gates.size()==17,"every reason has a number");
        resumeDipoActivity();
        ops.videoStopped=true;
        check(DanpungProjectionOwner.volumeGate()==9 && !DanpungProjectionOwner.allowMusicPanel(),"front camera or Bluetooth call");
        ops.videoStopped=false;
        check(DanpungProjectionOwner.allowMusicPanel(),"resume after pause, same foreground before callback");
        for(int mode:new int[]{115,115,2,2,115}) {
            ops.vehicleMode=mode;
            DanpungProjectionOwner.panelChanged();
            check(DanpungProjectionOwner.allowMusicPanel()==(mode==115),"re-read HU mode "+mode);
            check(DanpungProjectionOwner.volumeGate()==0,"the gauge does not depend on HU mode "+mode);
        }
        for(boolean active:new boolean[]{true,true,false,false}) {
            ops.vui=active;
            DanpungProjectionOwner.panelChanged();
            check(DanpungProjectionOwner.allowMusicPanel()!=active,"VUI guard "+active);
        }
        DanpungProjectionOwner.attach(cp);
        check(cp.app.registrations==1,"service has one lifecycle observer");
        DanpungProjectionOwner.PanelLifecycle listener=(DanpungProjectionOwner.PanelLifecycle)cp.app.listener;
        android.app.Activity activity=new com.daudio.app.dipo.ui.DipoActivity();
        DanpungProjectionOwner.screenPaused();
        listener.onActivityResumed(new android.app.Activity());
        check(listener.main.queue.isEmpty() && !DanpungProjectionOwner.allowMusicPanel(),"ignore another Activity");
        listener.main.rejectPost=true;
        listener.onActivityResumed(activity);
        check(!DanpungProjectionOwner.allowMusicPanel(),"rejected callback preserves pause");
        listener.main.rejectPost=false;
        listener.onActivityResumed(activity);
        listener.onActivityResumed(activity);
        check(listener.main.queue.size()==1 && !DanpungProjectionOwner.allowMusicPanel(),
                "wait until OEM resume completes, coalescing repeated callbacks");
        DanpungProjectionOwner.screenPaused();
        check(listener.main.queue.isEmpty(),"pause cancels queued resume");
        listener.run();
        check(!DanpungProjectionOwner.allowMusicPanel(),"pause wins over a late resume");
        listener.onActivityResumed(activity);
        owner().generation++;
        listener.main.drainDue();
        check(listener.paused,"native generation changed");
        owner().generation--;
        listener.onActivityResumed(activity);
        DanpungProjectionOwner.cpAutoFinalized(svc);
        DanpungProjectionOwner.cpAutoActivated(svc,1);
        listener.main.drainDue();
        check(!DanpungProjectionOwner.allowMusicPanel(),"old callback cannot authorize a new DiPO session");
        resumeDipoActivity();
        check(DanpungProjectionOwner.allowMusicPanel(),"fresh callback after session change");
        check(ops.playCalls==0 && ops.enterCalls==0 && ops.focusCalls==0 && ops.mainAudioCalls==0,
                "checking the panel must never start playback, request focus or launch an Activity");
        DanpungProjectionOwner.cpAutoFinalized(svc);
        check(!DanpungProjectionOwner.allowMusicPanel(),"finalized session releases panel");
        check(DanpungProjectionOwner.volumeGate()==1,"no session");
        DanpungProjectionOwner.cpAutoActivated(svc,2);
        check(!DanpungProjectionOwner.allowMusicPanel(),"wired has no S2 volume UI");
        check(DanpungProjectionOwner.volumeGate()==1,"wired");
        DanpungProjectionOwner.screenPaused();
        listener.onActivityResumed(activity);
        DanpungProjectionOwner.attach(new CarPlayService());
        check(cp.app.removals==1 && cp.app.listener==null && listener.main.queue.isEmpty(),"old service released");
        listener.onActivityResumed(activity);
        check(listener.main.queue.isEmpty(),"old observer is inert after replacement");
        CarPlayService replacement=owner().service;
        DanpungProjectionOwner.destroyed(replacement);
        DanpungProjectionOwner.destroyed(replacement);
        check(replacement.app.removals==1 && replacement.app.listener==null,"destroy removes observer exactly once");
        System.out.println("PASS testMusicPanelOwnership");
    }

    static void test06_carplayInitialAutoplayWindow() {
        reset(false);
        // 6a. Not ready at +600ms -> yields without consuming playAttempted -> plays 1x at +1500ms
        FakeAutoOps ops = new FakeAutoOps();
        DanpungProjectionOwner.AutoCarPlay.useOps(ops);
        Object svc = new Object();
        ops.activated = false;
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        DanpungProjectionOwner.cpAutoScreenEnabled(svc);
        ops.clock.advance(600);
        check(ops.playCalls == 0 && (DanpungProjectionOwner.AutoCarPlay.playback[0]&2)==0,
                "#6a +600ms not ready yields without consuming right");
        ops.activated = true;
        ops.clock.advance(900); // +1500ms
        check(ops.playCalls == 1 && ops.mainAudioCalls == 1, "#6a +1500ms plays 1x");
        ops.clock.advance(5000);
        check(ops.playCalls == 1, "#6a no duplicate play");

        // 6b. Ready at +600ms -> plays 1x at +600ms, 0 duplicate at +1500ms
        ops = new FakeAutoOps();
        DanpungProjectionOwner.AutoCarPlay.useOps(ops);
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        DanpungProjectionOwner.cpAutoScreenEnabled(svc);
        ops.clock.advance(600);
        check(ops.playCalls == 1, "#6b +600ms plays 1x");
        ops.clock.advance(5000);
        check(ops.playCalls == 1, "#6b +1500ms does not double-play");

        // 6c. Blocked (call/reverse) throughout initial window -> 0 plays, AND unblocking 20 min later -> 0 plays!
        ops = new FakeAutoOps();
        DanpungProjectionOwner.AutoCarPlay.useOps(ops);
        ops.phoneCall = 1;
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        DanpungProjectionOwner.cpAutoScreenEnabled(svc);
        ops.clock.advance(600);
        check(ops.playCalls == 0, "#6c +600ms blocked");
        ops.clock.advance(900); // +1500ms still blocked -> closes initial window!
        check(ops.playCalls == 0 && (DanpungProjectionOwner.AutoCarPlay.playback[0]&4)!=0,
                "#6c +1500ms closes initial window");
        // 20 minutes later, call ends & user returns to CarPlay screen
        ops.clock.advance(1200000);
        ops.phoneCall = 0;
        DanpungProjectionOwner.cpAutoScreenEnabled(svc);
        ops.clock.advance(10000);
        check(ops.playCalls == 0, "#6c 0 surprise playback 20 min after initial window closed");

        // 6d. Blocked at +1500ms without earlier screen enable -> 20 min later screen enable -> 0 plays!
        ops = new FakeAutoOps();
        DanpungProjectionOwner.AutoCarPlay.useOps(ops);
        ops.rearView = true;
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        ops.clock.advance(1500);
        check(ops.playCalls == 0, "#6d blocked at +1500ms");
        ops.clock.advance(1200000);
        ops.rearView = false;
        DanpungProjectionOwner.cpAutoScreenEnabled(svc);
        ops.clock.advance(10000);
        check(ops.playCalls == 0, "#6d 0 surprise playback when screen enabled 20 min later");

        // 6e. An actual session boundary opens a fresh initial window.
        DanpungProjectionOwner.cpAutoFinalized(svc);
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        ops.clock.advance(1500);
        check(ops.playCalls == 1, "#6e new session gets fresh initial window");

        // First connection arms as before, even with the map and radio in use.
        ops = new FakeAutoOps();
        DanpungProjectionOwner.AutoCarPlay.useOps(ops);
        publishSession(A, IDA);
        ops.foreground=false; ops.vehicleMode=2; ops.screen=2;
        DanpungProjectionOwner.cpAutoActivated(svc,1);
        ops.clock.advance(1500);
        check(ops.enterCalls==1 && ops.playCalls==1, "initial connection takes screen and plays");
        // A real wireless loss while the driver has the stock map/radio must preserve both.
        ops.musicPlaying=false; ops.mainAudio=2;
        DanpungProjectionOwner.cpAutoFinalized(svc);
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,0);
        check(DanpungProjectionOwner.cpHoldReconnectScreen(svc) && DanpungProjectionOwner.cpHoldReconnectAudio(svc),
                "protect initial TAKE offers, including OEM remembered modes");
        DanpungProjectionOwner.cpAutoActivated(svc,1);
        DanpungProjectionOwner.cpAutoActivated(svc,1);
        DanpungProjectionOwner.cpAutoScreenEnabled(svc);
        ops.clock.advance(120000);
        check(ops.enterCalls==1 && ops.playCalls==1 && ops.focusCalls==1, "MAP/radio retained across recovery and retries");
        // Snapshot CP playing before the OEM clears it, but recheck the vehicle mode at dispatch.
        ops.foreground=true; ops.vehicleMode=115; ops.musicPlaying=true; ops.mainAudio=1;
        DanpungProjectionOwner.cpAutoFinalized(svc);
        ops.musicPlaying=false; ops.mainAudio=2;
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,0);
        DanpungProjectionOwner.cpAutoActivated(svc,1);
        ops.foreground=false; ops.vehicleMode=2;
        ops.clock.advance(4000);
        check(ops.enterCalls==1 && ops.playCalls==1 && ops.focusCalls==1, "radio/map selected after reactivation wins");
        // An attributed explicit end is followed by ordinary first/selected-connection behavior.
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,1);
        DanpungProjectionOwner.cpAutoActivated(svc,1); ops.clock.advance(1500);
        check(ops.enterCalls==2 && ops.playCalls==2, "explicit disconnect does not taint next connect");
        // The authorized select can already have published and cleared explicitConnect at activation.
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,0);
        ops.musicPlaying=false; ops.mainAudio=2;
        owner().selectedAutoGeneration=owner().generation;
        check(!DanpungProjectionOwner.cpHoldReconnectScreen(svc) && !DanpungProjectionOwner.cpHoldReconnectAudio(svc),
                "approved generation keeps initial offers after a prior loss");
        DanpungProjectionOwner.cpAutoActivated(svc,1); ops.clock.advance(1500);
        check(ops.enterCalls==3 && ops.playCalls==3,"explicit selection preserves automatic entry and play");
        owner().selectedAutoGeneration=-1L;
        ops.foreground=true; ops.vehicleMode=115; ops.mainAudio=1; ops.musicPlaying=true;
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,0);
        ops.musicPlaying=false; ops.mainAudio=2;
        DanpungProjectionOwner.cpAutoActivated(svc,1); ops.clock.advance(1500);
        check(ops.enterCalls==4 && ops.playCalls==4,"CP screen and playing CP media can resume");

        // Keep a lost background session's screen/audio choices only for a verified same peer.
        ops.foreground=false; ops.musicPlaying=false; ops.mainAudio=2;
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,0);
        DanpungProjectionOwner.created(cp);
        check(!DanpungProjectionOwner.cpHoldReconnectScreen(svc)&&!DanpungProjectionOwner.cpHoldReconnectAudio(svc),
                "an unknown new peer must not inherit the previous device's hold");
        DanpungProjectionOwner.handshake(B);
        check(!DanpungProjectionOwner.cpHoldReconnectScreen(svc),"known different peer must not inherit a hold");
        DanpungProjectionOwner.handshake(A);
        check(DanpungProjectionOwner.cpHoldReconnectScreen(svc),"a fresh same-user handshake recognizes the recovery before details");
        check(!new DanpungProjectionOwner.ResumeIntent(null,false,false,0).matches(null),
                "unattributed session has no reusable screen/audio choice");

        // Developer resume is stricter than the default activation policy.
        reset(false);
        ops = new FakeAutoOps();
        DanpungProjectionOwner.AutoCarPlay.useOps(ops);
        SystemProperties.set("persist.danpung.music.resume","1");
        SystemProperties.set("sys.danpung.diag","1");
        publishSession(A, IDA);
        check(!DanpungProjectionOwner.cpAllowAutoPlayInit(svc),"no previous source on a cold connection");
        DanpungProjectionOwner.cpAutoActivated(svc,1); ops.clock.advance(4500);
        check(ops.playCalls==0 && ops.focusCalls==0,"cold connection with no music history");
        ops.mainAudio=1;ops.musicPlaying=true;
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,0);
        ops.mainAudio=2;ops.musicPlaying=false;
        DanpungProjectionOwner.cpAutoActivated(svc,1); ops.clock.advance(4500);
        check(ops.playCalls==1,"resume same CP owner with playing audio");
        ops.musicPlaying=false;
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,0);
        DanpungProjectionOwner.cpAutoActivated(svc,1); ops.clock.advance(4500);
        check(ops.playCalls==1 && ops.focusCalls==1,"pause before departure remains silent");
        ops.musicPlaying=true;
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,1);
        ops.musicPlaying=false;
        DanpungProjectionOwner.cpAutoActivated(svc,1); ops.clock.advance(4500);
        check(ops.playCalls==1,"explicit disconnect retires the resume");
        SystemProperties.set("sys.danpung.diag","0");
        DanpungProjectionOwner.AutoCarPlay.nativeEnded(1,1);
        DanpungProjectionOwner.cpAutoActivated(svc,1); ops.clock.advance(4500);
        check(ops.playCalls==2,"non-developer ignores stale setting");

        // V039 screen ownership 1 can coexist with a different foreground Activity and CP music.
        reset(false);
        ops = new FakeAutoOps();
        DanpungProjectionOwner.AutoCarPlay.useOps(ops);
        ops.screen=1; ops.foreground=false; ops.musicPlaying=true; ops.mainAudio=1;
        ops.sample=new DanpungProjectionOwner.ScreenSample(1,1,3);
        DanpungProjectionOwner.cpAutoActivated(svc,1);
        ops.clock.advance(1600);
        check(ops.enterCalls==1 && ops.playCalls==0 && ops.focusCalls==0,"raise missing screen once while CP music stays live");
        DanpungProjectionOwner.cpAutoActivated(svc,1); ops.clock.advance(1600);
        check(ops.enterCalls==1,"duplicate activation cannot launch the same missing Activity twice");
        for(int scenario=0;scenario<11;scenario++) {
            reset(false);
            ops=new FakeAutoOps(); DanpungProjectionOwner.AutoCarPlay.useOps(ops);
            ops.screen=1; ops.foreground=scenario==0; ops.musicPlaying=true; ops.mainAudio=1;
            ops.sample=new DanpungProjectionOwner.ScreenSample(1,1,3);
            if(scenario==1)ops.vehicleScreen=null;
            DanpungProjectionOwner.cpAutoActivated(svc,scenario==2?0:1);
            if(scenario==3)ops.vehicleScreen="stock.map";
            if(scenario==4)ops.rearView=true;
            if(scenario==5)ops.phoneCall=1;
            if(scenario==6)DanpungProjectionOwner.cpAutoFinalized(svc);
            if(scenario==7)ops.vehicleScreen=null;
            if(scenario==8)DanpungProjectionOwner.created(cp);
            if(scenario==9)DanpungProjectionOwner.aaStatusOverride=6;
            if(scenario==10) {
                ops.vehicleScreen="stock.map"; DanpungProjectionOwner.cpAutoActivated(svc,1);
            }
            ops.clock.advance(1600);
            check(ops.enterCalls==0 && ops.playCalls==0,"keep foreground, unknown, wired, user change, guards or stale task: "+scenario);
        }
        testSamePhoneReturn();
        testReturningSpp();
        testWirelessAutoOwnership();
        testAutoPlayInterruption();
        testWirelessPolicyLoss();
        DanpungProjectionOwner.AutoCarPlay.useOps(null);
        System.out.println("PASS test06_carplayInitialAutoplayWindow");
    }

    static void testReturningSpp() {
        for (String path : new String[]{"ready", "late", "both", "duplicate", "stale", "other",
                "wrong-user", "aa", "usb", "new-session", "manual", "deleted", "pending",
                "other-address", "other-transport", "missing", "power", "already-open", "adapter-changed"}) {
            reset(false);
            Bridge.sCpWireless = true; Bridge.sCpClient = true; Bridge.sSession = true; Bridge.sAddr = A;
            publishSession(A, IDA);
            Bridge.sBtcm.sppUp.add(A);
            if ("manual".equals(path)) owner().requestStopLocked();
            DanpungProjectionOwner.finalized(cp, 1);
            Bridge.sCpWireless = false; Bridge.sCpClient = false; Bridge.sCpConnected = false;
            Bridge.sSession = false;
            dipo.active = false;
            DanpungProjectionOwner.status(cp, 0);
            drain();
            Object ticket = DanpungProjectionOwner.queueToken();
            if (!"ready".equals(path)) {
                DanpungProjectionOwner.afterBtDetach();
                DanpungProjectionOwner.afterBtDetach();
            }
            if ("stale".equals(path)) DanpungProjectionOwner.bootstrap(B);
            if ("wrong-user".equals(path)) UserProfileManager.type = 1;
            if ("aa".equals(path)) DanpungProjectionOwner.aaStatusOverride = 6;
            if ("usb".equals(path)) Bridge.sUsb = true;
            if ("new-session".equals(path)) DanpungProjectionOwner.created(cp);
            if ("deleted".equals(path)) owner().deleted.put(A, Boolean.TRUE);
            if ("pending".equals(path)) owner().connectRequest = owner().active;
            if ("other-address".equals(path)) Bridge.sAddr = B;
            if ("other-transport".equals(path)) Bridge.sCpClient = true;
            if ("missing".equals(path)) Bridge.sBtcm.sppUp.clear();
            if ("adapter-changed".equals(path)) Bridge.sBtcm.onProbe=new Runnable() {
                public void run() { Bridge.sBtcm=new com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager(); }
            };
            if ("power".equals(path)) {
                try {
                    java.lang.reflect.Field f = owner().getClass().getDeclaredField("wirelessCycle");
                    f.setAccessible(true); f.setInt(owner(), -2);
                } catch (Exception error) { throw new AssertionError(error); }
            }
            if ("already-open".equals(path)) Bridge.sSession = true;
            if ("other".equals(path)) {
                DanpungProjectionOwner.returnWithSpp(B, ticket);
                Bridge.sBtcm.sppUp.clear();
            } else if (!"late".equals(path)) {
                DanpungProjectionOwner.returnWithSpp(A, ticket);
                if ("duplicate".equals(path)) DanpungProjectionOwner.returnWithSpp(A, ticket);
            }
            if ("late".equals(path)) {
                advance(2999L);
                check(Bridge.sppUps.isEmpty(), "late detach must wait");
            }
            advance(30000L);
            boolean restore = "ready".equals(path) || "late".equals(path)
                    || "both".equals(path) || "duplicate".equals(path);
            check(Bridge.sppUps.size() == (restore ? 1 : 0)
                    && (!restore || A.equals(Bridge.sppUps.get(0))) && Bridge.scheduled.isEmpty(),
                    "only the previous live SPP may recover once " + path);
        }
    }

    static void testSamePhoneReturn() {
        for (int minutes : new int[]{1, 5, 15}) for (int screen : new int[]{1, 2})
        for (String scenario : new String[]{"home", "map", "app", "late-frame", "background",
                "rear", "front", "call", "power", "dark", "voice", "aa", "unknown", "changed",
                "late-call", "interrupted", "same-user-new-owner", "radio", "disabled"}) {
            reset(false);
            final String test = scenario;
            FakeAutoOps ops = new FakeAutoOps() {
                public String prop(String key) {
                    return "disabled".equals(test) && key.endsWith("autoenter") ? "0" : "1";
                }
                public boolean videoSafe(Object s, boolean stopped) {
                    return !"front".equals(test) && super.videoSafe(s, stopped);
                }
                public int getScreen(Object s) {
                    if ("late-call".equals(test)) phoneCall = 1;
                    return super.getScreen(s);
                }
            };
            Object svc = new Object();
            Bridge.sCpWireless = true; Bridge.sCpClient = true; Bridge.sSession = true; Bridge.sAddr = A;
            publishSession(A, IDA);
            DanpungProjectionOwner.AutoCarPlay.useOps(ops);
            ops.foreground = !"background".equals(scenario);
            ops.musicPlaying = true; ops.mainAudio = 1;
            DanpungProjectionOwner.cpAutoActivated(svc, 1);
            // Detach and finalize before the initial fallback can fire.
            DanpungProjectionOwner.onSppDownDetach(A);
            DanpungProjectionOwner.cpAutoFinalized(svc);
            DanpungProjectionOwner.finalized(cp, 1);
            dipo.active = false; DanpungProjectionOwner.status(cp, 0); drain();
            Bridge.sCpWireless = false; Bridge.sCpClient = false; Bridge.sSession = false; Bridge.sAddr = null;
            ops.clock.advance(minutes * 60000L); advance(minutes * 60000L);
            check(ops.enterCalls == 0 && cp.connects == 0 && Bridge.scheduled.isEmpty(), "no polling during absence");
            check(DanpungProjectionOwner.allowAuto(A), "unrequested loss accepts the returning bonded peer");
            Bridge.sCpWireless = true; Bridge.sCpClient = true; Bridge.sSession = true; Bridge.sAddr = A;
            publishSession(A, IDA);
            ops.foreground = false; ops.screen = screen;
            ops.vehicleScreen = "unknown".equals(test) ? null : "map".equals(test) ? "stock.map"
                    : "app".equals(test) ? "other.app" : "stock.home";
            ops.sample = new DanpungProjectionOwner.ScreenSample(1, 1, "late-frame".equals(test) ? 1 : 3);
            ops.rearView = "rear".equals(test); ops.phoneCall = "call".equals(test) ? 1 : 0;
            ops.powerOff = "power".equals(test); ops.screenOn = !"dark".equals(test);
            ops.siri = "voice".equals(test);
            if ("aa".equals(test)) DanpungProjectionOwner.aaStatusOverride = 6;
            if ("radio".equals(test)) { ops.vehicleMode = 2; ops.musicPlaying = false; }
            String label = test + " " + minutes + "min screen=" + screen;
            boolean allow = "home".equals(test) || "map".equals(test) || "app".equals(test)
                    || "late-frame".equals(test) || "radio".equals(test);
            boolean initial = allow || "changed".equals(test) || "late-call".equals(test)
                    || "interrupted".equals(test) || "same-user-new-owner".equals(test);
            check(DanpungProjectionOwner.cpAllowAutoEnterInit(svc) == initial
                    && DanpungProjectionOwner.cpHoldReconnectScreen(svc) != initial, "return initial " + label);
            DanpungProjectionOwner.cpAutoActivated(svc, 1);
            DanpungProjectionOwner.cpAutoActivated(svc, 1);
            if ("changed".equals(test)) ops.vehicleScreen = "stock.settings";
            if ("interrupted".equals(test)) DanpungProjectionOwner.screenInterrupted();
            if ("same-user-new-owner".equals(test)) DanpungProjectionOwner.created(cp);
            ops.clock.advance(1200L);
            if ("late-frame".equals(test) && screen == 1) {
                check(ops.enterCalls == 0, "wait for first frame");
                ops.sample = new DanpungProjectionOwner.ScreenSample(1, 1, 3);
            }
            ops.clock.advance(14000L);
            check(ops.enterCalls == (allow ? 1 : 0), "return exactly once " + label);
            if ("radio".equals(test)) check(ops.focusCalls == 0 && ops.playCalls == 0,
                    "screen recovery leaves a new radio source alone");
            DanpungProjectionOwner.cpAutoFinalized(svc);
            DanpungProjectionOwner.AutoCarPlay.useOps(null);
        }
    }

    static void testAutoPlayInterruption() {
        for (final String point : new String[]{"focus-call", "main-rear", "focus-playing", "pause", "focus-retry",
                "audio-call", "before-focus", "before-play", "mode-switch"}) {
            reset(false);
            FakeAutoOps ops = new FakeAutoOps() {
                int checks;
                public boolean isMusicPlaying(Object svc) {
                    checks++;
                    if (checks == 1 && "before-focus".equals(point)) phoneCall = 1;
                    if (checks == 2 && "before-play".equals(point)) rearView = true;
                    return super.isMusicPlaying(svc);
                }
                public int getMainAudio(Object svc) {
                    if ("audio-call".equals(point)) phoneCall = 1;
                    if ("mode-switch".equals(point)) screenOn = false;
                    return super.getMainAudio(svc);
                }
                public boolean acquireAudioFocusAndMicom(Object svc) {
                    if ("focus-call".equals(point)) phoneCall = 1;
                    if ("focus-playing".equals(point)) musicPlaying = true;
                    return super.acquireAudioFocusAndMicom(svc);
                }
                public void requestMainAudio(Object svc) {
                    if ("main-rear".equals(point)) rearView = true;
                    super.requestMainAudio(svc);
                }
            };
            Object svc = new Object();
            DanpungProjectionOwner.AutoCarPlay.useOps(ops);
            boolean retry = "focus-retry".equals(point);
            boolean sent = "pause".equals(point);
            ops.focusGranted = !retry;
            DanpungProjectionOwner.cpAutoActivated(svc, 1);
            DanpungProjectionOwner.cpAutoScreenEnabled(svc);
            ops.clock.advance(600);
            check(ops.playCalls == (sent ? 1 : 0), "initial play " + point);
            if ("focus-call".equals(point) || "audio-call".equals(point) || "mode-switch".equals(point))
                check(ops.mainAudioCalls == 0, "late guard acquired MainAudio " + point);
            if ("before-focus".equals(point)) check(ops.focusCalls == 0, "call acquired focus");
            // A pause or the end of a call must not trigger another Play.
            ops.phoneCall = 0;
            ops.rearView = false;
            ops.musicPlaying = false;
            ops.focusGranted = true;
            ops.clock.advance(5000);
            check(ops.focusCalls == (retry ? 2 : "before-focus".equals(point) ? 0 : 1) && ops.playCalls == (sent || retry ? 1 : 0),
                    "unexpected focus or play on retry " + point);
            if (sent) check((cpFacts() & 72) == 64, "paused is not confirmed playback");
            DanpungProjectionOwner.cpAutoFinalized(svc);
        }
    }

    static void testWirelessPolicyLoss() {
        // Simulate a cached D.off result in the test VM. Never touch the device control directory.
        try {
            Class<?> policy = Class.forName("kr.danpung.usbexisting.WirelessPolicy");
            java.lang.reflect.Field ready = policy.getDeclaredField("ready");
            java.lang.reflect.Field checked = policy.getDeclaredField("checkedAt");
            ready.setAccessible(true);
            checked.setAccessible(true);
            for (int scenario=0; scenario<3; scenario++) {
                reset(false);
                publishSession(A, IDA);
                FakeAutoOps ops = new FakeAutoOps();
                DanpungProjectionOwner.AutoCarPlay.useOps(ops);
                Object svc = new Object();
                DanpungProjectionOwner.cpAutoActivated(svc, 1);
                Runnable delayed = ops.clock.queue.get(0).task;
                if (scenario != 0) {
                    publishSession(B, IDB);
                    if (scenario == 2) svc = new Object();
                    DanpungProjectionOwner.cpAutoActivated(svc, 1);
                }
                synchronized (policy) {
                    checked.setLong(null, System.nanoTime());
                    ready.setBoolean(null, false);
                    try {
                        if (scenario == 0) ops.clock.advance(1500);
                        else delayed.run();
                    } finally {
                        checked.setLong(null, 0L);
                    }
                }
                if (scenario == 0) ops.clock.advance(1200000);
                DanpungProjectionOwner.cpAutoScreenEnabled(svc);
                ops.clock.advance(600);
                int expected = scenario == 0 ? 0 : 1;
                check(ops.focusCalls == expected && ops.playCalls == expected,
                      "policy loss must retire only the matching window, scenario " + scenario);
            }
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    static int cpFacts() {
        try {
            java.lang.reflect.Field f = DanpungProjectionOwner.AutoCarPlay.class.getDeclaredField("sessionFacts");
            f.setAccessible(true);
            return f.getInt(null);
        } catch (Exception error) { throw new AssertionError(error); }
    }
    static void testWirelessAutoOwnership() {
        reset(false);
        publishSession(A, IDA);
        final Object old = new Object(), svc = new Object();
        FakeAutoOps ops = new FakeAutoOps();
        DanpungProjectionOwner.AutoCarPlay.useOps(ops);
        DanpungProjectionOwner.cpAutoActivated(old, 1);
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        int pending = ops.clock.queue.size();
        DanpungProjectionOwner.cpAutoScreenEnabled(old);
        int staleJobs = ops.clock.queue.size() - pending;
        check(cpFacts() == 17, "old CP screen not attributed to new service");
        DanpungProjectionOwner.cpAutoScreenEnabled(svc);
        check(cpFacts() == 19, "CP screen callback");
        ops.clock.advance(600);
        int staleScreen = ops.playCalls;
        check(cpFacts() == 87, "CP request is not playback");
        ops.clock.advance(3000);
        check(cpFacts() == 95, "CP playing observed on retry");
        ops.musicPlaying = false; // paused after initial playback
        int posts = ops.clock.queue.size();
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        int duplicateJobs = ops.clock.queue.size() - posts;
        ops.clock.advance(4000);
        int duplicatePlay = ops.playCalls;

        // A new native offer can precede the next DipoService activation, even for the same phone.
        int staleFocus = 0, stalePlay = 0;
        for (int scenario = 0; scenario < 5; scenario++) {
            reset(false);
            publishSession(A, IDA);
            ops = new FakeAutoOps();
            DanpungProjectionOwner.AutoCarPlay.useOps(ops);
            DanpungProjectionOwner.cpAutoActivated(svc, 1);
            if (scenario != 0) DanpungProjectionOwner.cpAutoScreenEnabled(svc);
            if (scenario == 2) {
                ops.focusGranted = false;
                ops.clock.advance(600);
                check(ops.focusCalls == 1, "initial focus denied before the retry");
                ops.focusGranted = true;
            }
            if (scenario == 3) {
                // A replacement service can reuse the same numeric generation.
                long generation = owner().generation;
                cp = new CarPlayService();
                cp.dipoService = dipo;
                DanpungProjectionOwner.attach(cp);
                drain();
                publishSession(B, IDB);
                check(owner().generation == generation, "owner counter reused");
            } else {
                publishSession(B, IDB);
                if (scenario == 4) publishSession(A, IDA);
            }
            int before = ops.focusCalls;
            ops.clock.advance(4000);
            staleFocus += ops.focusCalls - before;
            stalePlay += ops.playCalls;
        }
        check(staleJobs == 0 && staleScreen == 1 && duplicateJobs == 0 && duplicatePlay == 1
              && staleFocus == 0 && stalePlay == 0, "wireless stale screen queue=" + staleJobs
              + " plays=" + staleScreen + " duplicate jobs=" + duplicateJobs + " plays=" + duplicatePlay
              + " stale focus=" + staleFocus + " plays=" + stalePlay);
    }

    // ==================== #39: stopRetry 15 -> 17 fallback ====================
    static void test39_stopRetryFallback() {
        // 39a. Direct 17 -> 1x fallback, 0 premature status=4
        reset(true);
        publishSession(A, IDA);
        cp.disconnectQueue.add(CarPlayReturn.NOT_INITIALIZED);
        DanpungProjectionOwner.actions.disconnectPP(1, A, IDA, 1);
        drain();
        check(DipoService.stopDipoMsgs == 1, "#39a direct 17 calls stopDipoFallback 1x");
        check(countEvent("A/0=4") == 0, "#39a 0 premature status=4");
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        check(countEvent("A/0=4") == 1, "#39a real finalize posts status=4 1x");

        // 39b. 15 -> 17 on retry -> 1x fallback, 0 premature status=4
        reset(true);
        publishSession(A, IDA);
        cp.disconnectQueue.add(CarPlayReturn.NOT_FOUND);
        cp.disconnectQueue.add(CarPlayReturn.NOT_INITIALIZED);
        DanpungProjectionOwner.actions.disconnectPP(1, A, IDA, 1);
        drain();
        check(DipoService.stopDipoMsgs == 0, "#39b 0 fallback on initial 15");
        advance(500);
        check(DipoService.stopDipoMsgs == 1, "#39b 1x fallback on 15->17 retry");
        advance(2000);
        check(DipoService.stopDipoMsgs == 1, "#39b still 1x after later retry slot");
        check(countEvent("A/0=4") == 0, "#39b 0 premature status=4 before real finalize");
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        check(countEvent("A/0=4") == 1, "#39b real finalize posts status=4 1x");

        // 39c. 15 -> OK on retry -> 0 fallback
        reset(true);
        publishSession(A, IDA);
        cp.disconnectQueue.add(CarPlayReturn.NOT_FOUND);
        cp.disconnectQueue.add(CarPlayReturn.OK);
        DanpungProjectionOwner.actions.disconnectPP(1, A, IDA, 1);
        advance(3000);
        check(DipoService.stopDipoMsgs == 0, "#39c 15->OK invokes 0 fallback");

        // 39d. 15 -> generation change before retry -> 0 fallback even if queue had 17
        reset(true);
        publishSession(A, IDA);
        cp.disconnectQueue.add(CarPlayReturn.NOT_FOUND);
        cp.disconnectQueue.add(CarPlayReturn.NOT_INITIALIZED);
        DanpungProjectionOwner.actions.disconnectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp); // generation bumped
        advance(3000);
        check(DipoService.stopDipoMsgs == 0, "#39d generation change prevents late fallback");
        StringBuilder leaked=new StringBuilder();
        for (int mode=0;mode<6;mode++) {
            reset(true);
            publishSession(A,IDA);
            cp.disconnectQueue.add(CarPlayReturn.NOT_FOUND);
            cp.disconnectQueue.add(CarPlayReturn.NOT_INITIALIZED);
            if (mode==2) Bridge.sHandler.rejectDelayed=true;
            DanpungProjectionOwner.actions.disconnectPP(1,A,IDA,1);
            if (mode==3) UserProfileManager.type=1;
            drain();
            if (mode==0) Bridge.sUsb=true;
            if (mode==1) UserProfileManager.type=1;
            if (mode==4) replacePpService();
            if (mode==5) {
                DanpungProjectionOwner.finalized(cp,1);
                dipo.active=false;
                publishSession(B,IDB);
            }
            advance(4000);
            if (cp.disconnects!=(mode==3?0:1) || cp.reregisters!=0 || DipoService.stopDipoMsgs!=0)
                leaked.append(" stop").append(mode).append("=").append(cp.disconnects).append("/").append(DipoService.stopDipoMsgs);
            if(mode==2&&(owner().stopPeer!=null||owner().has(DanpungProjectionOwner.STOPPING)))leaked.append(" held");
            if(mode==2) {
                Bridge.sHandler.rejectDelayed=false;
                DanpungProjectionOwner.actions.disconnectPP(1,A,IDA,1);
                drain();
                if(cp.disconnects!=2)leaked.append(" retry-lost");
            }
        }
        for(int mode=0;mode<2;mode++) {
            reset(true);
            Bridge.sUsb=true;
            DanpungProjectionOwner.created(cp);
            DanpungProjectionOwner.started(cp,0);
            dipo.active=true;
            drain();
            final int action=mode;
            dipo.onActivatedRead=new Runnable() {public void run(){
                Bridge.sUsb=false;
                if(action==0)DanpungProjectionOwner.created(cp);
                else DanpungProjectionOwner.attach(new CarPlayService());
            }};
            DanpungProjectionOwner.actions.disconnectPP(1,A,IDA,0);
            drain();
            check(dipo.onActivatedRead==null,"R1 wired admission ran "+mode);
            if(cp.disconnects!=0)leaked.append(" wired").append(mode);
        }
        for (int mode=0; mode<3; mode++) {
            reset(true);
            if(mode==0) {
                publishSession(A,IDA);
                cp.disconnectQueue.add(CarPlayReturn.NOT_FOUND);
                DanpungProjectionOwner.actions.disconnectPP(1,A,IDA,1);
            } else {
                if(mode==2) { Bridge.sSession=true; Bridge.sAddr=B; }
                DanpungProjectionOwner.actions.connectPP(1,A,IDA,1);
            }
            drain();
            ServiceManager.setService("phoneprojection",null);
            for(int j=0;j<12;j++)advance(1000);
            if(owner().stopPeer!=null||owner().has(DanpungProjectionOwner.STOPPING)||owner().explicitConnect!=null
                    ||owner().activeAttempt!=null) leaked.append(" no-service").append(mode);
        }
        check(leaked.length()==0,"R1 late disconnect:"+leaked);
        System.out.println("PASS test39_stopRetryFallback");
    }

    // ==================== #40: Deferred connect during unposted created() ====================
    static void test40_deferredConnect() {
        // 40a. Latest valid deferred kept, no forced timeout abort, invalid does not overwrite, dispatches 1x on unposted end
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        advance(60000); // slow real-car negotiation -> 0 forced aborts!
        check(owner().explicitConnect != null && A.equals(owner().explicitConnect.address),
                "#40a no forced timeout abort after 60s");
        int before = Bridge.scheduled.size() + cp.connects;
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        DanpungProjectionOwner.actions.connectPP(1, C, IDC, 1);
        drain();
        DanpungProjectionOwner.actions.connectPP(1, X, IDX, 1); // invalid (no DB row) -> must NOT overwrite C!
        drain();
        check(Bridge.scheduled.size() + cp.connects == before, "#40a deferred does not abort A");
        // Current session ends unposted -> ONLY C dispatches 1x
        DanpungProjectionOwner.finalized(cp, 1);
        drain();
        check(owner().explicitConnect != null && C.equals(owner().explicitConnect.address),
                "#40a C dispatched 1x on unposted end");
        check(Bridge.scheduled.size() + cp.connects == before + 1, "#40a exactly 1 dispatch (C, not B)");

        // 40b. Same phone deferred, then current succeeds -> deferred cleared (0 extra connect on later end)
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(owner().deferredAttempt != null, "#40b same-phone deferred stored");
        DanpungProjectionOwner.handshake(A);
        DanpungProjectionOwner.details(cp, IDA, "02:00:00:00:00:01", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(owner().deferredAttempt == null && countEvent("A/0=3") == 1, "#40b cleared on success");
        int afterSuccess = Bridge.scheduled.size() + cp.connects;
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        check(Bridge.scheduled.size() + cp.connects == afterSuccess, "#40b 0 reconnect on later end");

        // 40c. Cancelled deferred -> 0 dispatch on unposted end
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        DanpungProjectionOwner.actions.cancelConnectionPP(1, B, IDB, 1);
        drain();
        int beforeEnd = Bridge.scheduled.size() + cp.connects;
        DanpungProjectionOwner.finalized(cp, 1);
        drain();
        check(Bridge.scheduled.size() + cp.connects == beforeEnd && owner().explicitConnect == null,
                "#40c cancelled deferred produces 0 connects");

        // 40d. Profile switch -> 0 dispatch on unposted end
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        UserProfileManager.type = 1;
        int beforeProfileEnd = Bridge.scheduled.size() + cp.connects;
        DanpungProjectionOwner.finalized(cp, 1);
        drain();
        check(Bridge.scheduled.size() + cp.connects == beforeProfileEnd,
                "#40d profile-switched deferred produces 0 connects");
        System.out.println("PASS test40_deferredConnect");
    }

    // ==================== #41: Independent slot cancellation ====================
    static void test41_independentSlotCancel() {
        // 41a. Cancel pending B during A's active explicit wait -> 0 B SPP, A intact!
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(owner().explicitConnect != null && A.equals(owner().explicitConnect.address) && Bridge.scheduled.size() == 1,
                "#41a A waiting");
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1); // pendingAttempt = B (not yet drained)
        DanpungProjectionOwner.actions.cancelConnectionPP(1, B, IDB, 1);
        drain();
        advance(3000);
        check(Bridge.scheduled.size() == 1 && A.equals(Bridge.scheduled.get(0)), "#41a 0 B SPP after cancel");
        check(owner().explicitConnect != null && A.equals(owner().explicitConnect.address), "#41a unrelated A kept intact");

        // 41b. Wrong serial or wrong user does NOT cancel pending B
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        DanpungProjectionOwner.actions.cancelConnectionPP(1, B, "OTHER-SERIAL", 1);
        UserProfileManager.type = 1;
        DanpungProjectionOwner.actions.cancelConnectionPP(1, B, IDB, 1);
        UserProfileManager.type = 0;
        drain();
        check(owner().explicitConnect != null && B.equals(owner().explicitConnect.address),
                "#41b wrong serial/user did not cancel B");

        // 41c. Late cancel of old attempt A never revokes newer attempt B (or newer A)
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.actions.cancelConnectionPP(1, A, IDA, 1); // queues op=3 for A1
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);          // queues op=1 for A2
        drain();
        check(owner().explicitConnect != null && A.equals(owner().explicitConnect.address) && Bridge.scheduled.size() == 2,
                "#41c newer A2 survives prior cancel of A1");

        // 41d. Late cancel of superseded A never revokes active B
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        DanpungProjectionOwner.actions.cancelConnectionPP(1, A, IDA, 1);
        drain();
        check(owner().explicitConnect != null && B.equals(owner().explicitConnect.address),
                "#41d late cancel of A does not touch B");
        System.out.println("PASS test41_independentSlotCancel");
    }

    // ==================== #42: Wired ownership & late wired finalize ====================
    static void test42_wiredOwnershipAndLateFinalize() {
        // 42a. Mere USB cable plug (Bridge.sUsb=true alone) does NOT cancel existing wireless reservation/session
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        Bridge.sUsb = true; // mere cable plug, no wired created/started!
        check(owner().explicitConnect != null && A.equals(owner().explicitConnect.address),
                "#42a mere cable plug keeps wireless reservation");
        check(cp.disconnects == 0, "#42a 0 disconnects on mere cable plug");
        Bridge.sUsb = false;

        // 42b. First confirmed wired ownership (created with sUsb=true) revokes wireless reservation;
        //      wired stop works 1x; next wireless selection works 1x; late wired finalized(0) only cleans wired gen!
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        Bridge.sUsb = true;
        DanpungProjectionOwner.created(cp);
        check(owner().explicitConnect == null && owner().has(DanpungProjectionOwner.WIRED), "#42b wired created revokes wireless reservation");
        DanpungProjectionOwner.started(cp, 0);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();

        // Wired disconnect request -> 1x
        DanpungProjectionOwner.actions.disconnectPP(1, "", "danpung-wired-cp", 0);
        drain();
        check(cp.disconnects == 1, "#42b wired stop works 1x");

        // USB unplugs and user selects wireless B BEFORE late wired finalized(0) arrives!
        Bridge.sUsb = false;
        dipo.active = false;
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        check(owner().explicitConnect != null && B.equals(owner().explicitConnect.address),
                "#42b wireless B selected 1x after wired");

        // Late wired finalized(0) arrives while wireless B is live -> must NOT damage wireless B!
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(B);
        DanpungProjectionOwner.details(cp, IDB, "02:00:00:00:00:02", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        DanpungProjectionOwner.finalized(cp, 0); // late wired finalize!
        DanpungProjectionOwner.finalized(cp, 0); // duplicate late wired finalize!
        check(DanpungProjectionOwner.labAttached(cp), "map registration follows the active wireless session");
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(owner().status3Confirmed() && !owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=3") == 1,
                "#42b late wired finalize spared wireless B: " + pp.events);

        // 42c. Wired ownership via started(cp, 0) (without sUsb at created) also revokes stale wireless reservation
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp); // sUsb was false
        DanpungProjectionOwner.started(cp, 0); // first confirmed wired ownership event!
        check(owner().explicitConnect == null && owner().has(DanpungProjectionOwner.WIRED), "#42c started(0) revokes wireless reservation");
        System.out.println("PASS test42_wiredOwnershipAndLateFinalize");
    }

    // ==================== #49: Profile-bound selection & isolation ====================
    static FakePp replacePpService() {
        FakeBinder replacement = new FakeBinder();
        FakePp now = new FakePp(replacement);
        IPPManager.Stub.map.put(replacement, now);
        ServiceManager.setService("phoneprojection", replacement);
        return now;
    }

    static void testR1_asyncAdmission() {
        StringBuilder leaked = new StringBuilder();
        for (int i=0; i<8; ++i) {
            reset(true);
            final int mode=i;
            final int[] hits={0};
            final Runnable change = new Runnable() { public void run() {
                hits[0]++;
                switch (mode) {
                    case 0: replacePpService(); break;
                    case 1: UserProfileManager.type=1; break;
                    case 2: Bridge.sUsb=true; break;
                    case 3: dipo.active=true; break;
                    case 4: Bridge.sBtcm=new com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager(); break;
                    case 5: BluetoothAdapter.instance.getRemoteDevice(A).bondState=BluetoothDevice.BOND_NONE; break;
                    case 6: DanpungProjectionOwner.actions.connectPP(1,B,IDB,1); break;
                    case 7: DanpungProjectionOwner.actions.cancelConnectionPP(1,A,IDA,1); break;
                }
            }};
            if (i==0) pp.onGetInfo=change;
            else if (i==1 || i>=5) pp.onGetInfo=new Runnable() { public void run() { dipo.onActivatedRead=change; } };
            else Bridge.sBtcm.onProbe=change;
            DanpungProjectionOwner.actions.connectPP(1,A,IDA,1);
            drain();
            check(hits[0]==1,"R1 did not reach selection callback "+i);
            if (Bridge.scheduled.contains(A) || Bridge.sppUps.contains(A) || cp.connects!=0
                    || owner().explicitConnect!=null && A.equals(owner().explicitConnect.address))
                leaked.append(" select").append(i).append("=").append(Bridge.scheduled.size());
            if (i==6 && !Bridge.scheduled.equals(Arrays.asList(B))) leaked.append(" B-lost");
        }
        for (int i=0; i<7; ++i) {
            reset(true);
            final int mode=i;
            Bridge.sSession=true;
            Bridge.sAddr=B;
            DanpungProjectionOwner.actions.connectPP(1,A,IDA,1);
            drain();
            check(owner().explicitConnect!=null && Bridge.scheduled.isEmpty(), "R1 waiting for detach "+i);
            if (i==0) UserProfileManager.type=1;
            else if (i==1) Bridge.sUsb=true;
            else if (i==2) dipo.active=true;
            else {
                Bridge.sSession=false;
                Bridge.sBtcm.onProbe=new Runnable() { public void run() {
                    if (mode==3) UserProfileManager.type=1;
                    if (mode==4) Bridge.sUsb=true;
                    if (mode==5) DanpungProjectionOwner.actions.cancelConnectionPP(1,A,IDA,1);
                    if (mode==6) dipo.active=true;
                }};
            }
            advance(1000);advance(1000);advance(1000);
            if (i<3 && !Bridge.sSession) leaked.append(" detach").append(i);
            if (!Bridge.scheduled.isEmpty() || !Bridge.sppUps.isEmpty()) leaked.append(" resume").append(i);
        }
        for (int i=0; i<2; ++i) {
            reset(true);
            publishSession(A, IDA);
            DanpungProjectionOwner.finalized(cp,1);
            dipo.active=false;
            pp.failNextStatus4=true;
            publishSession(B,IDB);
            check(pp.status4Calls==1,"R1 first failed attempt");
            final int mode=i;
            final FakePp[] fresh=new FakePp[1];
            pp.onRemoteQuery=new Runnable() { public void run() {
                fresh[0]=replacePpService();
                fresh[0].cpConnected=B;
                if (mode==1) {
                    try { owner().register(); } catch (Exception ex) { throw new AssertionError(ex); }
                }
            }};
            advance(250);
            check(fresh[0]!=null,"R1 end probe ran");
            if (pp.status4Calls!=1 || fresh[0].status4Calls!=0) leaked.append(" service").append(i);
            advance(3000);
            if (pp.status4Calls!=1 || fresh[0].status4Calls!=0 || !B.equals(fresh[0].cpConnected))
                leaked.append(" replay").append(i);
        }
        for (int i=0;i<5;i++) {
            reset(true);
            if (i<=1) {
                Bridge.sSession=true;
                Bridge.sAddr=B;
            }
            if (i==3||i==4) {
                publishSession(A,IDA);
                DanpungProjectionOwner.finalized(cp,1);
                dipo.active=false;
                DanpungProjectionOwner.status(cp,0);
                drain();
                if (i==4) cp.connectResult=CarPlayReturn.ERROR;
            }
            Bridge.sHandler.rejectDelayed=i!=0;
            DanpungProjectionOwner.actions.connectPP(1,A,IDA,1);
            drain();
            if (i==0) Bridge.sAddr=C;
            for (int j=0;j<12;j++) advance(1000);
            if (i==0&&(!Bridge.sSession||!Bridge.scheduled.isEmpty())) leaked.append(" detached C");
            if (owner().explicitConnect!=null || owner().activeAttempt!=null || owner().fallback!=null)
                leaked.append(" held").append(i);
        }
        check(leaked.length()==0,"R1 stale explicit or pending effects:"+leaked);
        System.out.println("PASS testR1_asyncAdmission");
    }

    static void test49_profileIsolation() {
        // 49a. Profile 0 selects A, switches 0->1 before details() -> 0 rows & 0 status=3 in Profile 1,
        //      and Profile 1 explicit selection of B succeeds 1x!
        reset(true);
        pp.putRow(B, IDB, 1, true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(A);
        UserProfileManager.type = 1; // profile switch before details()
        DanpungProjectionOwner.details(cp, IDA, "02:00:00:00:00:01", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        drain();
        check(pp.added.isEmpty() && pp.events.isEmpty(), "#49a 0 rows and 0 status=3 in Profile 1");

        // Profile 1 explicitly selects B -> supersedes Profile 0's unposted attempt and succeeds 1x!
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        check(owner().explicitConnect != null && B.equals(owner().explicitConnect.address) && owner().explicitConnect.user == 1,
                "#49a Profile 1 explicit B accepted 1x");
        publishSession(B, IDB);
        check(pp.events.equals(Arrays.asList("B/1=3")) && pp.added.isEmpty(),
                "#49a Profile 1 published B/1=3 cleanly: " + pp.events);

        // 49b. Profile switch 0->1 AFTER details() before publish() -> 0 rows & 0 status=3 in Profile 1
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(A);
        DanpungProjectionOwner.details(cp, IDA, "02:00:00:00:00:01", "Phone", null);
        UserProfileManager.type = 1;
        DanpungProjectionOwner.started(cp, 1);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.added.isEmpty() && pp.events.isEmpty(), "#49b 0 rows & 0 status=3 after details switch");

        // 49c. Control: 0 -> 1 -> 0 before details() publishes A/0=3 1x
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(A);
        UserProfileManager.type = 1;
        UserProfileManager.type = 0;
        DanpungProjectionOwner.details(cp, IDA, "02:00:00:00:00:01", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.events.equals(Arrays.asList("A/0=3")) && pp.added.isEmpty(), "#49c control 0->1->0 succeeds 1x");
        // Binder callbacks can retire a profile, pairing or PP binding while a status is being prepared.
        StringBuilder old=new StringBuilder();
        for (int i=0;i<5;i++) {
            reset(true);
            final int test=i;
            final FakePp[] rebound=new FakePp[1];
            Runnable change=new Runnable() { public void run() {
                if (test==0) UserProfileManager.type=1;
                else if (test==1) BluetoothAdapter.instance.getRemoteDevice(A).bondState=BluetoothDevice.BOND_NONE;
                else if (test==2) dipo.active=false;
                else {
                    FakeBinder replacement=new FakeBinder();
                    ServiceManager.setService("phoneprojection", replacement);
                    rebound[0]=new FakePp(replacement);
                    IPPManager.Stub.map.put(replacement, rebound[0]);
                }
            }};
            if (i==0 || i==4) {
                final Runnable action=change;
                pp.onReady=new Runnable(){public void run(){dipo.onActivatedRead=action;}};
            } else pp.onGetInfo=change;
            publishSession(A,IDA);
            check(pp.onGetInfo==null && pp.onReady==null && dipo.onActivatedRead==null,"#49d callback "+test);
            int expectedReady=(i==0||i==4)?1:0;
            if (i>=3) {
                FakePp now=rebound[0];
                if (now==null || now.readyCalls!=1 || now.status3Calls!=1 || now.addListenerCalls!=1
                        || !owner().status3Confirmed() || owner().manager!=now)
                    old.append(test).append(" new=").append(now==null?"null":now.readyCalls+"/"+now.events);
                DanpungProjectionOwner.actions.runningPP();
                drain();
                if(now==null || now.readyCalls!=2 || now.status3Calls!=2 || now.addListenerCalls!=1)
                    old.append(test).append(" runningPP did not refresh exactly once");
            }
            if(pp.readyCalls!=expectedReady || pp.status3Calls!=0 || i<3 && owner().status3Confirmed())
                old.append(test).append(" ready=").append(pp.readyCalls).append(" events=").append(pp.events);
        }
        check(old.length()==0,"#49d stale PP effects "+old);
        System.out.println("PASS test49_profileIsolation");
    }

    // ==================== #50: Decoupled & bounded status=4 retry ====================
    static void test50_owedEndDecoupledAndBounded() {
        // 50a. A finalized, B created early, first A=4 fails BEFORE remote acceptance ->
        //      B still publishes B=3 immediately; at +250ms A=4 reconciles 1x (even though remoteCp is now B!)
        //      and 0 A-end posted onto B!
        reset(true);
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        pp.failNextStatus4 = true; // fails before remote acceptance
        publishSession(B, IDB);
        check(countEvent("B/0=3") == 1, "#50a B published without being blocked by A=4 failure");
        check(countEvent("A/0=4") == 0 && pp.status4Calls == 1, "#50a first A=4 failed");
        check(B.equals(pp.cpConnected), "#50a remote cpConnected is now B");
        advance(250);
        check(countEvent("A/0=4") == 1 && countEvent("B/0=4") == 0,
                "#50a A=4 reconciled at +250ms, 0 A-end posted onto B: " + pp.events);
        check(pp.status4Calls == 2, "#50a total A=4 attempts = 2");

        // 50b. A=4 accepted on remote before reply lost (remoteCp became "") -> +250ms sees cleared -> 0 dup A=4
        reset(true);
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        pp.failNextStatus4 = true;
        pp.acceptBeforeFailStatus4 = true;
        DanpungProjectionOwner.created(cp);
        drain();
        check(pp.status4Calls == 1 && countEvent("A/0=4") == 1 && "".equals(pp.cpConnected),
                "#50b remote accepted A=4 before reply lost");
        advance(1000);
        check(pp.status4Calls == 1 && countEvent("A/0=4") == 1,
                "#50b 0 duplicate A=4 when remote already cleared");

        // 50c. Permanent A=4 failure -> bounded at END_MAX_TRIES (4), never blocks B
        reset(true);
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        pp.failAllStatus4 = true;
        publishSession(B, IDB);
        check(countEvent("B/0=3") == 1, "#50c B not blocked by permanent A=4 failure");
        advance(10000);
        check(pp.status4Calls == DanpungProjectionOwner.END_MAX_TRIES,
                "#50c retries bounded at " + DanpungProjectionOwner.END_MAX_TRIES + ", got " + pp.status4Calls);
        check(owner().owedEnds.isEmpty(), "#50c exhausted owed end dropped");

        // 50d. Single-session A=4 failure (no B) -> +250ms retry reconciles 1x (and runningPP reconciles without dup at +250ms)
        reset(true);
        publishSession(A, IDA);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        pp.failNextStatus4 = true;
        DanpungProjectionOwner.finalized(cp, 1);
        drain();
        check(countEvent("A/0=4") == 0 && pp.status4Calls == 1, "#50d first A=4 failed");
        advance(250);
        check(countEvent("A/0=4") == 1 && pp.status4Calls == 2, "#50d reconciled 1x at +250ms");
        advance(2000);
        check(countEvent("A/0=4") == 1 && pp.status4Calls == 2, "#50d 0 duplicate after reconcile");

        reset(true);
        publishSession(A, IDA);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        pp.failNextStatus4 = true;
        DanpungProjectionOwner.finalized(cp, 1);
        drain();
        check(countEvent("A/0=4") == 0 && pp.status4Calls == 1, "#50d2 first A=4 failed");
        DanpungProjectionOwner.actions.runningPP();
        drain();
        advance(1000);
        check(countEvent("A/0=4") == 1 && pp.status4Calls == 2, "#50d2 runningPP reconciled 1x, 0 dup at +250ms");

        // 50e. Same phone A reconnects and confirms A=3 -> drops stale OwedEnd(A)
        reset(true);
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        pp.failNextStatus4 = true;
        publishSession(A, IDA); // same phone A confirms A=3 on new gen
        advance(2000);
        check(countEvent("A/0=4") == 0, "#50e stale A=4 dropped once same phone A re-confirmed");
        // 50f. Binder can re-enter the profile service during either kind of end retry.
        for (int overlapping = 0; overlapping <= 1; overlapping++) {
            reset(true);
            publishSession(A, IDA);
            if (overlapping == 1) {
                DanpungProjectionOwner.finalized(cp, 1);
                dipo.active = false;
                pp.failNextStatus4 = true;
                publishSession(B, IDB);
            } else {
                dipo.active = false;
                DanpungProjectionOwner.status(cp, 0);
                drain();
                pp.failNextStatus4 = true;
                DanpungProjectionOwner.finalized(cp, 1);
                drain();
            }
            check(countEvent("A/0=4") == 0 && pp.status4Calls == 1, "#50f first A=4 failed");
            pp.onRemoteQuery = new Runnable() {
                @Override public void run() { UserProfileManager.type = 1; }
            };
            advance(250);
            check(UserProfileManager.type == 1, "#50f must exercise the reentrant binder query "+overlapping+" "+pp.events);
            check(countEvent("A/0=4") == 0 && pp.status4Calls == 1,
                    "#50f posted the old profile's end after the binder read, overlap=" + overlapping + " " + pp.events);
            UserProfileManager.type = 0;
        }
        String adopted = "";
        for(final int change : new int[]{0,1,2,3}) {
            reset(false);
            DanpungProjectionOwner.created(cp);
            DanpungProjectionOwner.handshake(A);
            BluetoothAdapter.instance.devices.put(A,new android.bluetooth.BluetoothDevice(A) {
                public int getBondState() {
                    if (change == 1) UserProfileManager.type = 1;
                    if (change == 2) DanpungProjectionOwner.handshake(B);
                    if (change == 3) Bridge.sUsb = true;
                    return BOND_BONDED;
                }
            });
            DanpungProjectionOwner.details(cp,IDA,"mock","Phone",null);
            if ((owner().active!=null)!=(change==0)) adopted += " "+change;
        }
        check(adopted.isEmpty(),"adopted stale details across bond query" + adopted);
        reset(false);
        BluetoothAdapter.instance.devices.put(A,new android.bluetooth.BluetoothDevice(A) {
            public int getBondState() { UserProfileManager.type=1; return BOND_BONDED; }
        });
        boolean autoApproved=DanpungProjectionOwner.allowAuto(A);
        check(UserProfileManager.type==1,"profile changed inside automatic bond check");
        UserProfileManager.type=0;
        boolean queueApproved=DanpungProjectionOwner.allowQueued(A,DanpungProjectionOwner.queueToken(),4);
        check(!autoApproved && !queueApproved && UserProfileManager.type==1,
                "profile changed in getBondState, auto="+autoApproved+" queued="+queueApproved);
        StringBuilder timers=new StringBuilder();
        for(int fault=0; fault<4; fault++) {
            reset(true);
            publishSession(A, IDA);
            dipo.active=false;
            DanpungProjectionOwner.status(cp,0);
            drain();
            pp.failNextStatus4=true;
            Bridge.sHandler.rejectDelayed=fault==0;
            DanpungProjectionOwner.finalized(cp,1);
            drain();
            Bridge.sHandler.rejectDelayed=false;
            check(pp.status4Calls==1, "one initial end");
            if(fault==0) {
                pp.failNextStatus4=true;
                DanpungProjectionOwner.actions.runningPP();
                drain();
                advance(251);
                if(pp.status4Calls!=3 || countEvent("A/0=4")!=1)timers.append(" refused");
            } else if(fault==1) {
                Runnable expired=null;
                for (Handler.Entry entry : Bridge.sHandler.queue) {
                    if(entry.task instanceof DanpungProjectionOwner.Work &&
                            ((DanpungProjectionOwner.Work)entry.task).operation==DanpungProjectionOwner.OP_END_RETRY)
                        expired=entry.task;
                }
                check(expired!=null,"first delayed end was queued");
                pp.failNextStatus4=true;
                advance(250);
                check(pp.status4Calls==2,"second attempt");
                expired.run();
                if(pp.status4Calls!=2)timers.append(" stale timer");
                advance(250);
                check(countEvent("A/0=4")==1,"new timer can still run");
            } else {
                final int change=fault;
                pp.onRemoteQuery=new Runnable() { public void run() {
                    pp.cpConnected="";
                    if(change==2)UserProfileManager.type=1;
                    else dipo.active=true;
                }};
                advance(250);
                if(owner().has(DanpungProjectionOwner.POSTED))timers.append(" inactive barrier ").append(fault);
                UserProfileManager.type=0;
            }
        }
        check(timers.length()==0,"end reconciliation:"+timers);
        // A profile service read is part of a delivery attempt, not an
        // unlimited free retry. It must never cause a write without proof.
        reset(true);
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        pp.failNextStatus4 = true;
        publishSession(B, IDB);
        check(!owner().owedEnds.isEmpty() && pp.status4Calls==1,"#50h one deferred A");
        UserProfileManager.errors=0;
        UserProfileManager.deny=true;
        try {
            for(int i=0;i<12;i++) advance(250);
            check(owner().owedEnds.isEmpty() && pp.status4Calls==1 && UserProfileManager.errors>0
                    && UserProfileManager.errors<=DanpungProjectionOwner.END_MAX_TRIES,
                    "#50h unbounded query attempts=" + UserProfileManager.errors);
        } finally { UserProfileManager.deny=false; }

        reset(true);
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        pp.failNextStatus4 = true;
        publishSession(B, IDB);
        pp.onRemoteQuery=new Runnable() {
            public void run() {
                ppBinder.onAlive=new Runnable() {
                    public void run() { UserProfileManager.type=1; }
                };
            }
        };
        advance(250);
        check(UserProfileManager.type==1 && pp.status4Calls==1 && countEvent("A/0=4")==0,
              "#50i last binder check changed profile before end " + pp.events);
        UserProfileManager.type=0;

        // A lost connection reply can only be reconciled against the
        // matching peer. A different nonempty answer does not prove A.
        for(boolean accepted:new boolean[]{true,false}) {
            reset(true);
            startUnactivated(A, IDA);
            pp.cpConnected=B;
            pp.failNextStatus3=true;
            pp.acceptBeforeFailStatus3=accepted;
            dipo.active=true;
            DanpungProjectionOwner.status(cp,1);
            drain();
            check(pp.status3Calls==1 && !owner().status3Confirmed(),"#50j missing uncertain start");
            DanpungProjectionOwner.finalized(cp,1);
            dipo.active=false;
            startUnactivated(B, IDB);
            advance(2000);
            check(countEvent("A/0=4")== (accepted?1:0) && countEvent("B/0=4")==0
                    && owner().owedEnds.isEmpty(), "#50j unrelated confirmation "+pp.events);
        }

        // Same peer, new session: the remote may commit status 3 before
        // its reply is lost. A delayed end still belongs to the old session.
        reset(true);
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        pp.failNextStatus4 = true;
        startUnactivated(A, IDA);
        pp.failNextStatus3 = pp.acceptBeforeFailStatus3 = true;
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.status4Calls==1 && countEvent("A/0=3")==2 && !owner().status3Confirmed(),
              "#50g need a lost status 3 reply and an outstanding end " + pp.events);
        advance(250);
        check(pp.status4Calls==1 && A.equals(pp.cpConnected) && countEvent("A/0=4")==0,
              "#50g old end cleared the new status 3 " + pp.events);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(owner().status3Confirmed() && owner().owedEnds.isEmpty() && pp.status3Calls==2,
              "#50g reconcile accepted session exactly once " + pp.events);

        System.out.println("PASS test50_owedEndDecoupledAndBounded");
    }

    static void startUnactivated(String addr, String serial) {
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(addr);
        DanpungProjectionOwner.details(cp, serial, "02:00:00:00:00:01", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        drain();
    }

    // ==================== #62: status3Confirmed reconciliation & no late status=3 ====================
    static void test62_status3Reconciliation() {
        // 62a. fail="ready" + same-phone re-tap -> recovers status=3 1x, 0 reconnects
        reset(true);
        startUnactivated(A, IDA);
        pp.failNextReady = true;
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.events.isEmpty() && pp.readyCalls == 1 && pp.status3Calls == 0, "#62a ready failed");
        int connBefore = cp.connects + Bridge.scheduled.size();
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(pp.events.equals(Arrays.asList("A/0=3")) && pp.readyCalls == 2 && pp.status3Calls == 1,
                "#62a re-tap recovered ready+status3 1x: " + pp.events);
        check(cp.connects + Bridge.scheduled.size() == connBefore, "#62a 0 reconnects");

        // 62b. fail="connected" (before acceptance) + same-phone re-tap -> recovers status=3 1x, 0 dup ready, 0 reconnects
        reset(true);
        startUnactivated(A, IDA);
        pp.failNextStatus3 = true;
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.events.isEmpty() && pp.readyCalls == 1 && pp.status3Calls == 1, "#62b status3 failed before acceptance");
        int connBeforeB = cp.connects + Bridge.scheduled.size();
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(pp.events.equals(Arrays.asList("A/0=3")) && pp.readyCalls == 1 && pp.status3Calls == 2,
                "#62b re-tap recovered status3 1x with 0 dup ready");
        check(cp.connects + Bridge.scheduled.size() == connBeforeB, "#62b 0 reconnects");

        // 62c. fail="connected" (accepted on remote, reply lost) + same-phone re-tap -> 0 dup ready, 0 dup status3, 0 reconnects!
        reset(true);
        startUnactivated(A, IDA);
        pp.failNextStatus3 = true;
        pp.acceptBeforeFailStatus3 = true;
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.events.equals(Arrays.asList("A/0=3")) && pp.status3Calls == 1 && !owner().status3Confirmed(),
                "#62c remote accepted before reply lost");
        int connBeforeC = cp.connects + Bridge.scheduled.size();
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(owner().status3Confirmed() && pp.readyCalls == 1 && pp.status3Calls == 1 && pp.events.equals(Arrays.asList("A/0=3")),
                "#62c reconciled from remote with 0 dup status3 and 0 dup ready");
        check(cp.connects + Bridge.scheduled.size() == connBeforeC, "#62c 0 reconnects");

        // 62d. Already confirmed + same-phone re-tap -> 0 duplicate side effects, 0 reconnects
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(pp.readyCalls == 1 && pp.status3Calls == 1 && cp.connects + Bridge.scheduled.size() == connBeforeC,
                "#62d confirmed re-tap has 0 side effects");

        // 62e. Ended before recovery (fail="ready" and fail="connected" before acceptance) -> 0 late status=3, 0 status=4
        for (boolean failReady : new boolean[]{true, false}) {
            reset(true);
            startUnactivated(A, IDA);
            if (failReady) pp.failNextReady = true;
            else pp.failNextStatus3 = true;
            dipo.active = true;
            DanpungProjectionOwner.status(cp, 1);
            drain();
            check(pp.events.isEmpty(), "#62e unposted before end");
            DanpungProjectionOwner.finalized(cp, 1);
            // Re-tap while nativeFinalized=true and dipo.active still true -> 0 late status=3!
            DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
            dipo.active = false;
            DanpungProjectionOwner.status(cp, 0);
            DanpungProjectionOwner.actions.runningPP();
            advance(60000);
            check(pp.events.isEmpty() && pp.status4Calls == 0,
                    "#62e ended before recovery posts 0 late status=3 and 0 status=4: " + pp.events);
        }

        // 62f. Ended after remote-accepted fail="connected" -> cleans up remote with status=4 1x, 0 late status=3
        reset(true);
        startUnactivated(A, IDA);
        pp.failNextStatus3 = true;
        pp.acceptBeforeFailStatus3 = true;
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        check(pp.events.equals(Arrays.asList("A/0=3", "A/0=4")) && pp.status3Calls == 1 && pp.status4Calls == 1,
                "#62f remote-accepted unconfirmed end cleans up with status=4 1x: " + pp.events);
        System.out.println("PASS test62_status3Reconciliation");
    }

    // ==================== Cycle 1 Adversarial Regressions (C1-04..C1-12) ====================
    static void testCycle1_c1_04_themeClimateMultiGen() {
        // C1-04 (1a): A->B overlap with late A finalized at +15s (>2s DanpungTheme OVERLAP_HOLD_MS)
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        advance(15000);
        DanpungProjectionOwner.finalized(cp, 1); // late A finalize at +15s while B is live
        drain();
        check(DanpungTheme.channelEndCalls == 0 && DanpungTheme.openSessions() >= 1L,
                "C1-04a live B ThemeChannels must stay open at +15s: end=" + DanpungTheme.channelEndCalls
                        + " open=" + DanpungTheme.openSessions());
        check(DanpungClimate.finalizedCalls == 0, "C1-04a climate not finalized while B live");
        check(countEvent("A/0=4") == 1 && countEvent("B/0=3") == 1 && countEvent("B/0=4") == 0,
                "C1-04a events: " + pp.events);
        // Real B end closes ThemeChannels 1x and DanpungClimate 1x (attributed inside 3s window)
        DanpungProjectionOwner.controllerRemoved(cp, IDB);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        check(DanpungTheme.channelEndCalls == 1 && DanpungTheme.openSessions() == 0L,
                "C1-04a real B end closes ThemeChannels 1x");
        check(DanpungClimate.finalizedCalls == 1, "C1-04a real B end finalizes climate 1x");

        // C1-04 (1b): A->B->C overlap with late A & B finalized at +500ms while C is live
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        publishSession(C, IDC);
        advance(500);
        DanpungProjectionOwner.finalized(cp, 1); // late A
        DanpungProjectionOwner.finalized(cp, 1); // late B
        drain();
        check(DanpungTheme.channelEndCalls == 0 && DanpungTheme.openSessions() >= 1L,
                "C1-04b live C ThemeChannels open across A->B->C overlap");
        check(DanpungClimate.finalizedCalls == 0, "C1-04b climate not finalized while C live");
        check(countEvent("A/0=4") == 1 && countEvent("B/0=4") == 1 && countEvent("C/0=3") == 1 && countEvent("C/0=4") == 0,
                "C1-04b events: " + pp.events);
        // Real C end at +500ms (still within 2s hold!) drains DanpungTheme 2->1->0 and finalizes climate 1x
        DanpungProjectionOwner.controllerRemoved(cp, IDC);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        check(DanpungTheme.channelEndCalls == 1 && DanpungTheme.openSessions() == 0L,
                "C1-04b real C end closes ThemeChannels 1x");
        check(DanpungClimate.finalizedCalls == 1, "C1-04b real C end finalizes climate 1x");

        // C1-04 (2): B explicit disconnect first at +500ms (ownerDisconnect=1), then late passive A at +600ms
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        advance(500);
        DanpungProjectionOwner.actions.disconnectPP(1, B, IDB, 1);
        drain();
        DanpungProjectionOwner.finalized(cp, 1); // B explicit stop first
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        advance(100);
        DanpungProjectionOwner.finalized(cp, 1); // late passive A second
        drain();
        check(DanpungClimate.finalizedCalls == 1,
                "C1-04(2) DanpungClimate.finalized called exactly 1x, got " + DanpungClimate.finalizedCalls);
        check(DanpungTheme.channelEndCalls == 1 && DanpungTheme.openSessions() == 0L,
                "C1-04(2) ThemeChannels ended 1x");
        check(DanpungTheme.lastEndOwnerDisconnect == 1,
                "C1-04(2) DanpungTheme received B's ownerDisconnect=1, got " + DanpungTheme.lastEndOwnerDisconnect);
        check(countEvent("A/0=4") == 1 && countEvent("B/0=4") == 1, "C1-04(2) both ends posted: " + pp.events);
        System.out.println("PASS testCycle1_c1_04_themeClimateMultiGen");
    }

    static void testCycle1_c1_05_ambiguousAndRetiringTtl() {
        // C1-05 (1a): Duplicate A finalized(1) while B live clears ambiguousFinalizeGen when live==true;
        // subsequent delayed status(0) from A with transient dipo.active=false must NOT kill live B!
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        DanpungProjectionOwner.finalized(cp, 1); // duplicate A while dipo.active==true -> OP_RECHECK_FINALIZE
        drain(); // live==true -> MUST clear ambiguousFinalizeGen = -1L!
        check(recheckGeneration() == -1L, "C1-05(1a) ambiguousFinalizeGen cleared when live==true");
        dipo.active = false; // simulated delayed af(0) from A
        DanpungProjectionOwner.status(cp, 0);
        drain();
        dipo.active = true;
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 0,
                "C1-05(1a) delayed status(0) did NOT kill live B: " + pp.events);

        // C1-05 (1b): Same when af(0) arrives BEFORE B publishes
        reset(true);
        publishSession(A, IDA);
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(B);
        DanpungProjectionOwner.details(cp, IDB, "02:00:00:00:00:02", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        DanpungProjectionOwner.finalized(cp, 1); // dup A while dipo.active==true
        drain();
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=3") == 1 && countEvent("B/0=4") == 0,
                "C1-05(1b) B still publishes 1x: " + pp.events);

        // C1-05 (1c): Real-car async DipoService.ct() ordering after A retires during B:
        // Bridge.sHandler drains OP_RECHECK_FINALIZE while dipo.active is STILL true, THEN main thread
        // runs DipoService.ct() -> cpAutoFinalized(svc); dipo.setDiPOConnectStatus(5); status(cp, 5); drain().
        // At +500ms (inside 3s handover window), genuine B teardown carries B attribution (controllerRemoved(cp, IDB));
        // unattributed +500ms status(5) is covered as P1 negative case in testP1_dualIphoneLateStatus5SharedField30().
        // At +60_000ms (outside 3s handover window), passive finalized(cp, 1) closes B immediately.
        for (long delayMs : new long[]{500L, 60000L}) {
            reset(true);
            publishSession(A, IDA);
            publishSession(B, IDB);
            DanpungProjectionOwner.finalized(cp, 1); // A retires -> action == 1
            drain();
            check(countEvent("A/0=4") == 1 && countEvent("B/0=3") == 1 && countEvent("B/0=4") == 0,
                    "C1-05(1c) B live after A retirement delayMs=" + delayMs);
            advance(delayMs);
            // Native CarPlay thread fires finalized(cp, 1) BEFORE DipoService.ct() runs on main thread
            DanpungProjectionOwner.finalized(cp, 1);
            drain(); // Bridge.sHandler runs BEFORE main thread sets dipo status=5!
            if (delayMs == 500L) {
                DanpungProjectionOwner.controllerRemoved(cp, IDB);
            }
            // Main thread now runs DipoService.ct():
            DanpungProjectionOwner.cpAutoFinalized(DipoService.at);
            dipo.setDiPOConnectStatus(5);
            DanpungProjectionOwner.status(cp, 5);
            drain();
            check(owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 1,
                    "C1-05(1c) async ct() finalized B and posted B/0=4 1x delayMs=" + delayMs + ": " + pp.events);
            check(DanpungClimate.finalizedCalls == 1 && DanpungTheme.channelEndCalls == 1,
                    "C1-05(1c) climate/theme finalized 1x delayMs=" + delayMs
                            + " clim=" + DanpungClimate.finalizedCalls + " th=" + DanpungTheme.channelEndCalls);
        }

        // C1-05 (2a): Unfinalized wireless created() (onSessionFailed) followed 60s later by B -> B's passive end posts B/0=4 1x!
        reset(true);
        DanpungProjectionOwner.created(cp); // never started, never finalized (onSessionFailed)
        advance(60000);
        publishSession(B, IDB);
        check(pp.events.equals(Arrays.asList("B/0=3")), "C1-05(2a) B published");
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        check(owner().has(DanpungProjectionOwner.FINALIZED) && pp.events.equals(Arrays.asList("B/0=3", "B/0=4")),
                "C1-05(2a) stale orphan did NOT swallow B finalized: " + pp.events);

        // C1-05 (2b): Unfinalized wireless created() + B starts 1s later + B runs 25s (>20s TTL) -> retiring slot pruned!
        reset(true);
        DanpungProjectionOwner.created(cp);
        advance(1000);
        publishSession(B, IDB);
        advance(25000);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        check(owner().has(DanpungProjectionOwner.FINALIZED) && pp.events.equals(Arrays.asList("B/0=3", "B/0=4")),
                "C1-05(2b) expired retiring slot pruned before B finalized: " + pp.events);

        // C1-05 (2c): Orphan wired slot (onSessionFailed) must NOT leave owner.has(DanpungProjectionOwner.WIRED)==true after wired finalized(0)
        for (long gapMs : new long[]{500L, 60000L}) {
            reset(true);
            Bridge.sUsb = true;
            DanpungProjectionOwner.created(cp); // orphan wired 1
            advance(gapMs);
            DanpungProjectionOwner.created(cp); // wired 2
            DanpungProjectionOwner.started(cp, 0);
            Bridge.sUsb = false;
            DanpungProjectionOwner.finalized(cp, 0);
            check(!owner().has(DanpungProjectionOwner.WIRED), "C1-05(2c) nativeWired cleared after finalized(0) gapMs=" + gapMs);
        }
        System.out.println("PASS testCycle1_c1_05_ambiguousAndRetiringTtl");
    }

    static void testCycle1_c1_06_ownerConcurrentWaiterAndPpRestart() throws Exception {
        // C1-06 (1): T1 BIND_IN_FLIGHT on bA, T2 waits holding bA, ServiceManager swaps to bB,
        // T3 binds & confirms bB while bA.alive is still true -> T2 must NOT overwrite bB with bA!
        reset(true);
        final FakeBinder bA = new FakeBinder();
        final FakePp mA = new FakePp(bA);
        mA.addEntered = new CountDownLatch(1);
        mA.addRelease = new CountDownLatch(1);
        ServiceManager.setService("phoneprojection", bA);
        IPPManager.Stub.map.put(bA, mA);

        Thread t1 = new Thread(new Runnable() {
            public void run() { try { owner().register(); } catch (Exception e) { throw new RuntimeException(e); } }
        });
        Thread t2 = new Thread(new Runnable() {
            public void run() { try { owner().register(); } catch (Exception e) { throw new RuntimeException(e); } }
        });
        t1.start();
        check(mA.addEntered.await(5, TimeUnit.SECONDS), "C1-06 t1 entered addPPActionListener on bA");
        t2.start();
        Thread.sleep(40); // t2 is waiting on actions with bA
        final FakeBinder bB = new FakeBinder();
        final FakePp mB = new FakePp(bB);
        ServiceManager.setService("phoneprojection", bB);
        IPPManager.Stub.map.put(bB, mB);
        check(owner().register(), "C1-06 T3 binds & confirms bB");
        mA.addRelease.countDown();
        t1.join(5000);
        t2.join(5000);
        check(mA.addListenerCalls == 1, "C1-06 mA adds == 1, got " + mA.addListenerCalls);
        check(mB.addListenerCalls == 1, "C1-06 mB adds == 1, got " + mB.addListenerCalls);
        check(owner().register() && mB.addListenerCalls == 1 && owner().manager == mB,
                "C1-06 T4 sees confirmed bB with 0 duplicates");

        // C1-06 (3a): PPService restarts via binderDied while session A is live -> reconciles ready+status=3 1x onto bNew
        reset(true);
        publishSession(A, IDA);
        check(pp.events.equals(Arrays.asList("A/0=3")), "C1-06(3a) live on old PP");
        FakeBinder oldBinder = ppBinder;
        FakeBinder newBinder = new FakeBinder();
        FakePp newPp = new FakePp(newBinder);
        newPp.putRow(A, IDA, 0, true);
        ServiceManager.setService("phoneprojection", newBinder);
        IPPManager.Stub.map.put(newBinder, newPp);
        oldBinder.die(); // triggers onPpBinderChanged() -> post(0, null)
        drain();
        check(newPp.addListenerCalls == 1 && newPp.readyCalls == 1 && newPp.events.equals(Arrays.asList("A/0=3")),
                "C1-06(3a) binderDied reconciled live A onto new PP: ready=" + newPp.readyCalls + " ev=" + newPp.events);
        // Subsequent status(1) and re-tap cause 0 duplicates on new PP
        DanpungProjectionOwner.status(cp, 1);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(newPp.readyCalls == 1 && newPp.status3Calls == 1, "C1-06(3a) 0 dupes after reconcile");

        // C1-06 (3b): PPService restarts in ServiceManager BEFORE oldBinder.die() -> re-tap connectPP(A) reconciles 1x!
        reset(true);
        publishSession(A, IDA);
        FakeBinder newBinder2 = new FakeBinder();
        FakePp newPp2 = new FakePp(newBinder2);
        newPp2.putRow(A, IDA, 0, true);
        ServiceManager.setService("phoneprojection", newBinder2);
        IPPManager.Stub.map.put(newBinder2, newPp2);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(newPp2.addListenerCalls == 1 && newPp2.readyCalls == 1 && newPp2.events.equals(Arrays.asList("A/0=3")),
                "C1-06(3b) re-tap reconciled live A onto replaced PP: ready=" + newPp2.readyCalls + " ev=" + newPp2.events);
        System.out.println("PASS testCycle1_c1_06_ownerConcurrentWaiterAndPpRestart");
    }

    static void testCycle1_c1_09_connectSilent6Cleanup() {
        reset(true);
        // Simulate profile switching 0 -> 1 after getWLDeviceInfo passes inside connect(), triggering 'connect silent 6'
        pp.onGetInfo = new Runnable() {
            public void run() { UserProfileManager.type = 1; }
        };
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        UserProfileManager.type = 0; // driver returns to profile 0
        advance(60000);
        check(owner().explicitConnect == null && owner().activeAttempt == null && owner().sessionOriginUser() == -1,
                "C1-09 connect silent 6 released explicitConnect/activeAttempt/sessionOriginUser");
        DanpungProjectionOwner.aaStatusOverride = 6;
        check(!DanpungProjectionOwner.allowAuto(A), "C1-09 aborted A cannot hijack active AA");
        DanpungProjectionOwner.aaStatusOverride = 0;
        check(DanpungProjectionOwner.allowAuto(B), "C1-09 idle B is not blocked");
        System.out.println("PASS testCycle1_c1_09_connectSilent6Cleanup");
    }

    static void testCycle1_c1_10_uncertainStatus3Overlap() {
        // C1-10a: Uncertain status=3 (accepted on remote, reply lost) + B overlap + A finalized -> A/0=4 sent 1x!
        reset(true);
        startUnactivated(A, IDA);
        pp.failNextStatus3 = true;
        pp.acceptBeforeFailStatus3 = true;
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.events.equals(Arrays.asList("A/0=3")) && !owner().status3Confirmed() && owner().status3Attempted(),
                "C1-10a A uncertain start recorded");
        publishSession(B, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // late A finalize
        drain();
        check(countEvent("A/0=4") == 1 && countEvent("B/0=3") == 1 && countEvent("B/0=4") == 0,
                "C1-10a A/0=4 sent 1x after uncertain start + overlap: " + pp.events);

        // C1-10b: Control — status=3 failed BEFORE remote acceptance (cpConnected == "") + B created + A finalized -> 0 stray A/0=4
        reset(true);
        startUnactivated(A, IDA);
        pp.failNextStatus3 = true; // before acceptance
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.events.isEmpty() && "".equals(pp.cpConnected), "C1-10b A not accepted on remote");
        DanpungProjectionOwner.created(cp); // B created, not yet published
        DanpungProjectionOwner.finalized(cp, 1); // A finalized
        drain();
        check(countEvent("A/0=4") == 0 && pp.status4Calls == 0,
                "C1-10b 0 stray A/0=4 when remote never accepted: calls=" + pp.status4Calls);
        System.out.println("PASS testCycle1_c1_10_uncertainStatus3Overlap");
    }

    static void testCycle1_c1_11_endMaxTriesPreserved() {
        // C1-11a: 4 failed status=4 attempts in publish(), followed by generation bump -> total MUST stay 4 (not 8)!
        reset(true);
        publishSession(A, IDA);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        pp.failAllStatus4 = true;
        DanpungProjectionOwner.finalized(cp, 1);
        advance(5000);
        check(pp.status4Calls == 4, "C1-11a exhausted 4 tries before bump, got " + pp.status4Calls);
        DanpungProjectionOwner.created(cp); // generation bump
        advance(5000);
        check(pp.status4Calls == 4, "C1-11a total status4Calls stays 4 after bump, got " + pp.status4Calls);

        // C1-11b: Generation bump mid-RPC on try #2 (triesBefore=1) -> carries tries=2, only 2 more tries (4 total!)
        reset(true);
        publishSession(A, IDA);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        pp.failAllStatus4 = true;
        DanpungProjectionOwner.finalized(cp, 1);
        drain(); // try #1 fails -> currentEndTries = 1, retry scheduled at +250ms
        check(pp.status4Calls == 1, "C1-11b try #1 failed");
        pp.onStatus4BeforeFail = new Runnable() {
            public void run() { DanpungProjectionOwner.created(cp); } // bump generation mid-RPC on try #2!
        };
        advance(5000);
        check(pp.status4Calls == 4, "C1-11b mid-RPC bump preserves exact 4-try bound, got " + pp.status4Calls);
        System.out.println("PASS testCycle1_c1_11_endMaxTriesPreserved");
    }

    static void testCycle1_c1_12_blockedEarlySppAndDeadBootstrap() {
        // C1-12 (1): connectPP(A) -> cancelConnectionPP(A) (puts 0:A in blocked) -> connectPP(A) + early allowAuto(A)
        // with sBtcm==null -> early SPP MUST still be buffered and replayed 1x upon approval!
        reset(true);
        Bridge.sBtcm = null;
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        DanpungProjectionOwner.actions.cancelConnectionPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1); // ATTEMPT_VERIFYING while 0:A still in blocked
        check(!DanpungProjectionOwner.allowAuto(A), "C1-12(1) buffered during ATTEMPT_VERIFYING");
        drain();
        check(Bridge.sppUps.equals(Arrays.asList(A)), "C1-12(1) early SPP replayed 1x after prior cancel: " + Bridge.sppUps);

        // C1-12 (2a): detach=true path with dead SPP -> sendDetach clears earlySppSeen, bootstrapPeer schedules SPP (no onSppUp!)
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        Bridge.sSession = true;
        Bridge.sAddr = B; // another phone's BT attach is live -> forces detach=true!
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        check(!DanpungProjectionOwner.allowAuto(A), "C1-12(2a) early SPP buffered");
        drain(); // sendDetach() sent + resume scheduled at +1000ms
        Bridge.sSession = false; // iAP2 confirms detach; A's SPP is NOT connected (sBtcm.sppUp empty!)
        advance(1000);
        check(Bridge.sppUps.isEmpty() && Bridge.scheduled.equals(Arrays.asList(A)),
                "C1-12(2a) detach path with dead SPP calls scheduleSppConnect, not onSppUp: ups="
                        + Bridge.sppUps + " sched=" + Bridge.scheduled);

        // C1-12 (2b): Learned peer 5s fallback with dead SPP -> bootstrapPeer calls scheduleSppConnect, not onSppUp!
        reset(true);
        publishSession(A, IDA); // learns A
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        DanpungProjectionOwner.aaStatusOverride = 6;
        cp.connectResult = CarPlayReturn.OK;
        // Simulate early SPP while sSession=true (so connect() did not immediately call onSppUp at line 2137),
        // then 5s expire() runs bootstrapOnce() -> bootstrapPeer() after >5s with dead SPP!
        Bridge.sSession = true;
        Bridge.sAddr = B;
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        check(!DanpungProjectionOwner.allowAuto(A), "C1-12(2b) early SPP buffered");
        drain();
        Bridge.sSession = false;
        advance(5100); // >5s -> expire() -> bootstrapOnce() -> bootstrapPeer(), SPP is dead & >5s old!
        check(Bridge.sppUps.isEmpty() && Bridge.scheduled.equals(Arrays.asList(A)),
                "C1-12(2b) >5s fallback with dead SPP schedules SPP instead of stale onSppUp: ups="
                        + Bridge.sppUps + " sched=" + Bridge.scheduled);
        System.out.println("PASS testCycle1_c1_12_blockedEarlySppAndDeadBootstrap");
    }

    // ==================== Cycle 2 Adversarial Regressions (C2-01..C2-06) ====================
    static void testCycle2_c2_01_sessionFailed() {
        // REPRO-1a (1): connectPP(A) -> created(cp) -> sessionFailed(cp) releases explicitConnect, clears Bridge.sCpClient,
        // allows subsequent allowAuto(B) and connectPP(B) immediately!
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        Bridge.sCpClient = true;
        DanpungProjectionOwner.sessionFailed(cp);
        DanpungProjectionOwner.cpAutoFinalized(DipoService.at);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 5);
        drain();
        check(owner().explicitConnect == null && !owner().has(DanpungProjectionOwner.SEEN) && owner().has(DanpungProjectionOwner.FINALIZED),
                "C2-01(1a) sessionFailed released explicitConnect and createdSeen");
        check(!Bridge.sCpClient && Bridge.cpFinalizedCalls == 1,
                "C2-01(1a) Bridge.onCpSessionFinalized cleared sCpClient");
        check(DanpungTheme.channelEndCalls == 1 && DanpungClimate.finalizedCalls == 1,
                "C2-01(1a) Theme and Climate finalized 1x");
        check(DanpungProjectionOwner.allowAuto(B), "C2-01(1a) allowAuto(B) unblocked");
        int beforeB = Bridge.scheduled.size() + cp.connects;
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        check(owner().explicitConnect != null && B.equals(owner().explicitConnect.address)
                && Bridge.scheduled.size() + cp.connects == beforeB + 1,
                "C2-01(1a) connectPP(B) dispatched 1x after sessionFailed");

        // REPRO-1a (2): deferredAttempt B queued during A's created() is promoted 1x on sessionFailed(cp)
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        int beforeDef = Bridge.scheduled.size() + cp.connects;
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        check(owner().deferredAttempt != null, "C2-01(1a-def) B deferred while A negotiating");
        DanpungProjectionOwner.sessionFailed(cp);
        drain();
        check(owner().explicitConnect != null && B.equals(owner().explicitConnect.address)
                && Bridge.scheduled.size() + cp.connects == beforeDef + 1,
                "C2-01(1a-def) B promoted 1x when A hit sessionFailed");

        // A fails before the worker has verified C. A previous deferred B
        // must not replace C or send a second connect on the same generation.
        for (boolean endByFailure : new boolean[]{true, false}) {
            reset(true);
            DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
            drain();
            DanpungProjectionOwner.created(cp);
            int dispatched = Bridge.scheduled.size() + cp.connects;
            DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
            drain();
            check(owner().deferredAttempt != null, "B deferred before newer tap");
            DanpungProjectionOwner.actions.connectPP(1, C, IDC, 1);
            check(owner().pendingAttempt != null && C.equals(owner().connectRequest.address), "newer tap pending");
            if (endByFailure) DanpungProjectionOwner.sessionFailed(cp);
            else DanpungProjectionOwner.finalized(cp, 1);
            drain();
            check(owner().deferredAttempt == null && owner().explicitConnect != null
                    && C.equals(owner().explicitConnect.address) && Bridge.scheduled.size() + cp.connects == dispatched + 1,
                    "deferred B cannot replace pending C on terminal callback; B selected="
                            + (owner().explicitConnect != null && B.equals(owner().explicitConnect.address))
                            + " net commands=" + (Bridge.scheduled.size() + cp.connects - dispatched));
        }

        // REPRO-1b: Live published A -> overlapping B created() -> B hits sessionFailed() ->
        // A finalized(1) at +500ms AND at +15s runs Theme/Climate/Bridge/deferred cleanup!
        for (long lateMs : new long[]{500L, 15000L}) {
            reset(true);
            publishSession(A, IDA);
            DanpungProjectionOwner.created(cp); // B overlaps A (pushes A into retiring)
            Bridge.sCpClient = true;
            // Also defer C while B is negotiating!
            dipo.active = false;
            DanpungProjectionOwner.actions.connectPP(1, C, IDC, 1);
            drain();
            check(owner().deferredAttempt != null, "C2-01(1b) C deferred during B");
            DanpungProjectionOwner.sessionFailed(cp); // B fails while A is still in retiring
            drain();
            check(owner().has(DanpungProjectionOwner.FINALIZED) && !owner().has(DanpungProjectionOwner.SEEN) && owner().has(DanpungProjectionOwner.OWED),
                    "C2-01(1b) failedFinalizeOwed armed while retiring A remains");
            check(DanpungTheme.channelEndCalls == 0 && DanpungClimate.finalizedCalls == 0,
                    "C2-01(1b) Theme/Climate wait for retiring A");
            advance(lateMs);
            DanpungProjectionOwner.finalized(cp, 1); // A finishes at +500ms or +15s
            drain();
            check(DanpungClimate.finalizedCalls == 1 && DanpungTheme.channelEndCalls == 1 && DanpungTheme.openSessions() == 0L,
                    "C2-01(1b) Theme/Climate finalized 1x on last retiring drain lateMs=" + lateMs
                            + " clim=" + DanpungClimate.finalizedCalls + " th=" + DanpungTheme.channelEndCalls);
            check(!Bridge.sCpClient && Bridge.cpFinalizedCalls == 1, "C2-01(1b) Bridge cleared on drain");
            check(DanpungProjectionOwner.BtRetention.wirelessEndNs == -1L,
                  "C2-01(1b) retention timer must be absent even on late finalize");
            SystemProperties.set("persist.danpung.cp.keepbt", "1");
            check(!DanpungProjectionOwner.BtRetention.keep(), "C2-01(1b) stale setting cannot override stock BT");
            SystemProperties.set("persist.danpung.cp.keepbt", "");
            check(countEvent("A/0=4") == 1, "C2-01(1b) A/0=4 posted 1x: " + pp.events);
            check(owner().explicitConnect != null && C.equals(owner().explicitConnect.address),
                    "C2-01(1b) deferred C promoted 1x once retiring A drained");
        }

        // Wired sessionFailed clears nativeWired and finalizes climate/theme 1x
        reset(true);
        Bridge.sUsb = true;
        DanpungProjectionOwner.created(cp);
        check(owner().has(DanpungProjectionOwner.WIRED), "C2-01 wired created");
        Bridge.sUsb = false;
        DanpungProjectionOwner.sessionFailed(cp);
        check(!owner().has(DanpungProjectionOwner.WIRED) && !owner().has(DanpungProjectionOwner.SEEN) && DanpungClimate.finalizedCalls == 1,
                "C2-01 wired sessionFailed cleaned nativeWired & climate");

        // C2-01 Case 1A: Retiring wireless A fires onSessionFailed() after connectPP(B) approved explicitConnect=B,
        // BEFORE B's created() -> A retires & posts A/0=4 1x, while B's explicitConnect/queueToken/pendingHandshake/origin stay intact!
        reset(true);
        publishSession(A, IDA);
        dipo.active = false;
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        check(owner().explicitConnect != null && B.equals(owner().explicitConnect.address) && !owner().has(DanpungProjectionOwner.SEEN),
                "C2-01(1A) B approved before created()");
        Object tokenB = owner().queueToken;
        int originB = owner().sessionOriginUser();
        DanpungProjectionOwner.sessionFailed(cp); // retiring A fails before B's created()
        drain();
        check(countEvent("A/0=4") == 1, "C2-01(1A) retiring A posted A/0=4 1x: " + pp.events);
        check(owner().retiring.isEmpty(), "C2-01(1A) retiring list drained cleanly");
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && owner().explicitConnect != null && B.equals(owner().explicitConnect.address),
                "C2-01(1A) B explicitConnect stays live & unfinalized");
        check(owner().queueToken == tokenB && owner().sessionOriginUser() == originB,
                "C2-01(1A) B queueToken & sessionOriginUser untouched");
        check(DanpungTheme.channelEndCalls == 0 && DanpungClimate.finalizedCalls == 0,
                "C2-01(1A) Theme/Climate untouched while B is connecting");
        // B proceeds to publish cleanly
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(B);
        DanpungProjectionOwner.details(cp, IDB, "02:00:00:00:00:02", "PhoneB", null);
        DanpungProjectionOwner.started(cp, 1);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(countEvent("B/0=3") == 1 && countEvent("B/0=4") == 0, "C2-01(1A) B published 1x: " + pp.events);

        // C2-01 Case 1A-learned: learned B has pendingHandshake==B -> retiring A sessionFailed preserves pendingHandshake!
        reset(true);
        publishSession(B, IDB); // learns B
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        publishSession(A, IDA);
        dipo.active = false;
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        check(B.equals(owner().pendingHandshake), "C2-01(1A-learned) pendingHandshake==B before retiring A fails");
        Object tokenBL = owner().queueToken;
        DanpungProjectionOwner.sessionFailed(cp); // retiring A ends via sessionFailed
        drain();
        check(countEvent("A/0=4") == 1 && B.equals(owner().pendingHandshake) && owner().queueToken == tokenBL && !owner().has(DanpungProjectionOwner.FINALIZED),
                "C2-01(1A-learned) pendingHandshake & queueToken preserved for learned B: " + pp.events);

        // C2-01 Case 1B: Single phone A connectPP(A) approved (createdSeen==false, retiring empty),
        // then onSessionFailed() fires before created() -> releases explicitConnect/activeAttempt & unblocks allowAuto(B)!
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        check(owner().explicitConnect != null && A.equals(owner().explicitConnect.address) && !owner().has(DanpungProjectionOwner.SEEN),
                "C2-01(1B) A approved before created()");
        Bridge.sCpClient = true;
        DanpungProjectionOwner.sessionFailed(cp);
        drain();
        check(owner().explicitConnect == null && owner().activeAttempt == null && owner().has(DanpungProjectionOwner.FINALIZED),
                "C2-01(1B) explicitConnect & activeAttempt released even when createdSeen==false");
        check(!Bridge.sCpClient && Bridge.cpFinalizedCalls == 1, "C2-01(1B) Bridge cleared 1x");
        check(DanpungTheme.channelEndCalls == 1 && DanpungClimate.finalizedCalls == 1,
                "C2-01(1B) Theme/Climate finalized 1x");
        check(DanpungProjectionOwner.allowAuto(B), "C2-01(1B) allowAuto(B) unblocked immediately");

        // C2-01 Case 1C: REPRO-1b overlap where B fails via sessionFailed() (failedFinalizeOwed=true),
        // AND retiring A ALSO ends via sessionFailed() instead of finalized(1) (both within 20s and after >20s TTL)!
        for (long lateMs : new long[]{500L, 25000L}) {
            reset(true);
            publishSession(A, IDA);
            DanpungProjectionOwner.created(cp); // B overlaps A -> A pushed to retiring
            Bridge.sCpClient = true;
            dipo.active = false;
            DanpungProjectionOwner.actions.connectPP(1, C, IDC, 1);
            drain();
            check(owner().deferredAttempt != null, "C2-01(1C) C deferred while B negotiating");
            DanpungProjectionOwner.sessionFailed(cp); // B fails -> nativeFinalized=true, failedFinalizeOwed=true
            drain();
            check(owner().has(DanpungProjectionOwner.FINALIZED) && owner().has(DanpungProjectionOwner.OWED), "C2-01(1C) failedFinalizeOwed armed");
            check(DanpungTheme.channelEndCalls == 0 && DanpungClimate.finalizedCalls == 0,
                    "C2-01(1C) Theme/Climate wait for retiring A");
            advance(lateMs);
            DanpungProjectionOwner.sessionFailed(cp); // A ALSO ends via sessionFailed!
            drain();
            check(owner().retiring.isEmpty() && !owner().has(DanpungProjectionOwner.OWED),
                    "C2-01(1C) retiring drained & failedFinalizeOwed cleared lateMs=" + lateMs);
            check(DanpungTheme.channelEndCalls == 1 && DanpungClimate.finalizedCalls == 1 && DanpungTheme.openSessions() == 0L,
                    "C2-01(1C) Theme/Climate finalized 1x on 2nd sessionFailed lateMs=" + lateMs);
            check(!Bridge.sCpClient && Bridge.cpFinalizedCalls == 1, "C2-01(1C) Bridge cleared on 2nd sessionFailed");
            check(DanpungProjectionOwner.BtRetention.wirelessEndNs == -1L,
                  "C2-01(1C) retention timer must be absent even on late finalize");
            SystemProperties.set("persist.danpung.cp.keepbt", "1");
            check(!DanpungProjectionOwner.BtRetention.keep(), "C2-01(1C) stale setting cannot override stock BT");
            SystemProperties.set("persist.danpung.cp.keepbt", "");
            check(countEvent("A/0=4") == 1, "C2-01(1C) A/0=4 posted 1x lateMs=" + lateMs + ": " + pp.events);
            check(owner().explicitConnect != null && C.equals(owner().explicitConnect.address),
                    "C2-01(1C) deferred C promoted 1x lateMs=" + lateMs);
        }
        System.out.println("PASS testCycle2_c2_01_sessionFailed");
    }

    static void testCycle2_c2_02_and_c2_05_deleteAndOwnerBinder() throws Exception {
        DeleteTestHelper.runCycle2DeleteTests();

        // C2-05 (2): Owner.register() commits manager & managerBindGen atomically under actions lock (monotonic)
        reset(true);
        final FakeBinder bA = new FakeBinder();
        final FakePp mA = new FakePp(bA);
        mA.addEntered = new CountDownLatch(1);
        mA.addRelease = new CountDownLatch(1);
        ServiceManager.setService("phoneprojection", bA);
        IPPManager.Stub.map.put(bA, mA);
        Thread t1 = new Thread(new Runnable() {
            public void run() { try { owner().register(); } catch (Exception e) { throw new RuntimeException(e); } }
        });
        t1.start();
        check(mA.addEntered.await(5, TimeUnit.SECONDS), "C2-05(2) t1 entered bA");
        final FakeBinder bB = new FakeBinder();
        final FakePp mB = new FakePp(bB);
        ServiceManager.setService("phoneprojection", bB);
        IPPManager.Stub.map.put(bB, mB);
        check(owner().register() && owner().manager == mB, "C2-05(2) T2 confirmed bB");
        long genB = owner().managerBindGen;
        mA.addRelease.countDown(); // t1 finishes stale bA after bB already committed!
        t1.join(5000);
        check(owner().manager == mB && owner().managerBindGen == genB,
                "C2-05(2) stale t1 never overwrote manager/managerBindGen backwards");
        System.out.println("PASS testCycle2_c2_02_and_c2_05_deleteAndOwnerBinder");
    }

    static void testCycle2_c2_03_connectDeadSpp() {
        // REPRO-4a: Unlearned A with sBtcm != null & SPP disconnected (e.g. allowAuto came from scheduleSppConnect)
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        check(!DanpungProjectionOwner.allowAuto(A), "C2-03(4a) buffered during ATTEMPT_VERIFYING");
        drain(); // Bridge.sBtcm.sppUp is EMPTY -> MUST call scheduleSppConnect, NOT onSppUp!
        check(Bridge.sppUps.isEmpty() && Bridge.scheduled.equals(Arrays.asList(A)),
                "C2-03(4a) unlearned dead SPP calls scheduleSppConnect: ups=" + Bridge.sppUps + " sched=" + Bridge.scheduled);

        // REPRO-4b: Learned A with sBtcm != null & SPP disconnected -> 0 onSppUp calls!
        reset(true);
        publishSession(A, IDA); // learns A
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 0);
        drain();
        DanpungProjectionOwner.aaStatusOverride = 6;
        cp.connectResult = CarPlayReturn.OK;
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        check(!DanpungProjectionOwner.allowAuto(A), "C2-03(4b) buffered for learned A");
        drain(); // sBtcm.sppUp is EMPTY -> 0 bogus onSppUp!
        check(Bridge.sppUps.isEmpty() && cp.connects == 1,
                "C2-03(4b) learned dead SPP makes 0 bogus onSppUp calls: ups=" + Bridge.sppUps);

        // onSppDownDetach clears pendingAttempt.earlySppSeen while ATTEMPT_VERIFYING (even with sBtcm==null)
        reset(true);
        Bridge.sBtcm = null;
        DanpungProjectionOwner.aaStatusOverride = 6;
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        check(!DanpungProjectionOwner.allowAuto(A), "C2-03(down) buffered");
        DanpungProjectionOwner.onSppDownDetach(A); // SPP dropped during verifying!
        drain();
        check(Bridge.sppUps.isEmpty() && owner().explicitConnect == null,
                "C2-03(down) onSppDownDetach cleared earlySppSeen so dead SPP was not replayed");
        System.out.println("PASS testCycle2_c2_03_connectDeadSpp");
    }

    static void testCycle2_c2_04_unsolicitedProfileIsolation() {
        // REPRO-5a: Auto/unsolicited attach starts in Profile 0 (bootstrap -> created),
        // driver switches 0 -> 1 BEFORE details() -> 0 DB rows added and 0 status=3 in Profile 1!
        reset(true);
        check(DanpungProjectionOwner.allowAuto(A), "C2-04(5a) auto allowed in Profile 0");
        DanpungProjectionOwner.bootstrap(A);
        DanpungProjectionOwner.created(cp);
        UserProfileManager.type = 1; // driver switches profile before details()
        DanpungProjectionOwner.details(cp, IDA, "02:00:00:00:00:01", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.added.isEmpty() && pp.events.isEmpty(),
                "C2-04(5a) 0 rows & 0 status=3 in Profile 1: added=" + pp.added + " ev=" + pp.events);

        // REPRO-5b: Profile switches 0 -> 1 between bootstrap(A) and created(cp) -> still 0 rows & 0 status=3 in Profile 1!
        reset(true);
        DanpungProjectionOwner.bootstrap(A);
        UserProfileManager.type = 1;
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.details(cp, IDA, "02:00:00:00:00:01", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.added.isEmpty() && pp.events.isEmpty(),
                "C2-04(5b) 0 rows & 0 status=3 when switched before created: added=" + pp.added + " ev=" + pp.events);

        // Control: 0 -> 1 -> 0 before details() publishes A/0=3 1x with 0 added rows
        reset(true);
        DanpungProjectionOwner.bootstrap(A);
        DanpungProjectionOwner.created(cp);
        UserProfileManager.type = 1;
        UserProfileManager.type = 0;
        DanpungProjectionOwner.details(cp, IDA, "02:00:00:00:00:01", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(pp.added.isEmpty() && pp.events.equals(Arrays.asList("A/0=3")),
                "C2-04 control 0->1->0 succeeds: " + pp.events);
        System.out.println("PASS testCycle2_c2_04_unsolicitedProfileIsolation");
    }

    static void testCycle2_c2_06_promotedDeferredQueueReject() {
        // REPRO-6: worker.post returns false when finalized() promotes deferredAttempt -> revokes pendingAttempt/connectRequest!
        reset(true);
        DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
        drain();
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        check(owner().deferredAttempt != null, "C2-06 B deferred");
        Bridge.sHandler.rejectPost = true;
        DanpungProjectionOwner.finalized(cp, 1);
        Bridge.sHandler.rejectPost = false;
        check(owner().pendingAttempt == null && owner().connectRequest == null,
                "C2-06 queue refusal revoked promoted pendingAttempt & connectRequest");
        System.out.println("PASS testCycle2_c2_06_promotedDeferredQueueReject");
    }

    // ==================== Consensus #1: Ambiguous duplicate end + failed/intermediate lookup protection ====================
    static void testConsensus01_ambiguousDuplicateEndAndFailedLookup() {
        // 1a. A duplicate end + initial lookup -1 / exception / null service -> B preserved (0 closes), recovers on 4
        for (int faultKind = 0; faultKind < 3; faultKind++) {
            reset(true);
            publishSession(A, IDA);
            publishSession(B, IDB);
            DanpungProjectionOwner.finalized(cp, 1); // A retires
            drain();
            if (faultKind == 0) dipo.connectStatusOverride = -1; // RemoteException inside DiPOManager
            else if (faultKind == 1) dipo.connectStatusThrow = new RuntimeException("binder fault");
            else cp.dipoService = null;
            DanpungProjectionOwner.finalized(cp, 1); // duplicate A end during failed lookup!
            check(!owner().has(DanpungProjectionOwner.FINALIZED) && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                    "#1a initial failed lookup preserved B kind=" + faultKind);
            // Lookup recovers to 4 (SESSION_ACTIVATED) before recheck runs
            dipo.connectStatusOverride = -2;
            dipo.connectStatusThrow = null;
            cp.dipoService = dipo;
            dipo.active = true;
            drain();
            check(!owner().has(DanpungProjectionOwner.FINALIZED) && recheckGeneration() == -1L
                    && countEvent("B/0=4") == 0 && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                    "#1a recovered 4 keeps B alive kind=" + faultKind);
        }

        // A second start can change the lifecycle while keeping the owner generation.
        // The old delayed lookup must not spend the new lookup budget.
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.finalized(cp,1);
        drain();
        long beforeRestart = owner().generation;
        dipo.connectStatusOverride=-1;
        DanpungProjectionOwner.finalized(cp,1);
        drain();
        check(endState()[1]==1 && recheckGeneration()==beforeRestart, "old timer posted");
        int[] oldReceipt=endState();
        DanpungProjectionOwner.started(cp,1);
        drain();
        check(owner().generation==beforeRestart, "restart kept generation");
        DanpungProjectionOwner.finalized(cp,1);
        drain();
        check(oldReceipt!=endState() && recheckGeneration()==beforeRestart
                && endState()[1]==1, "new activation has its first retry");
        advance(250);
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && endState()[1]==2,
                "a stale restart timer spent the new activation budget");
        advance(250);
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && !recheckArmed(), "new activation still bounded");

        // 1b. A duplicate end + initial lookup 4, then recheck lookup -1 -> B preserved across bounded rechecks,
        //     and 3x -1 exhaustion finishes unconfirmed (B close = 0, climate/theme = 0, no further retries)!
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        dipo.connectStatusCalls = 0;
        DanpungProjectionOwner.finalized(cp, 1); // initial lookup sees 4 -> posts OP_RECHECK_FINALIZE
        dipo.connectStatusOverride = -1;         // recheck lookup now returns -1!
        drain();                                 // Attempt 1 (-1) -> schedules Attempt 2 (+250ms)
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && recheckGeneration() == owner().generation
                && endState()[1] == 1L && countEvent("B/0=4") == 0
                && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                "#1b attempt 1 (-1) preserves B and schedules retry 2");
        advance(250);                            // Attempt 2 (-1) -> schedules Attempt 3 (+500ms)
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && recheckGeneration() == owner().generation
                && endState()[1] == 2L && countEvent("B/0=4") == 0,
                "#1b attempt 2 (-1) preserves B and schedules retry 3");
        advance(250);                            // Attempt 3 (-1) -> exhausted as unconfirmed!
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && recheckGeneration() == -1L && !recheckArmed()
                && countEvent("B/0=4") == 0 && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                "#1b 3x -1 exhaustion finishes unconfirmed with B preserved");
        int callsAfterExhaust = dipo.connectStatusCalls;
        advance(5000);
        check(dipo.connectStatusCalls == callsAfterExhaust && !owner().has(DanpungProjectionOwner.FINALIZED)
                && countEvent("B/0=4") == 0 && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                "#1b no runaway rechecks after 3x exhaustion");
        check(callsAfterExhaust == 4, "#1b exact 1 initial + 3 bounded rechecks = 4 calls, got " + callsAfterExhaust);

        // 1b2. Initial -1 + 3x -1 rechecks -> exact 1 initial + 3 rechecks = 4 calls, B preserved (0 closes)!
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        dipo.connectStatusCalls = 0;
        dipo.connectStatusOverride = -1;
        DanpungProjectionOwner.finalized(cp, 1); // initial -1 -> posts OP_RECHECK_FINALIZE
        advance(5000);                           // drains all 3 bounded rechecks
        check(dipo.connectStatusCalls == 4 && !owner().has(DanpungProjectionOwner.FINALIZED) && recheckGeneration() == -1L
                && countEvent("B/0=4") == 0 && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                "#1b2 initial -1 + 3x -1 bounded at 4 total lookups, B preserved: calls=" + dipo.connectStatusCalls);

        // 1c. Intermediate states 1 (IAP2CONNECTED), 2 (SESSION_INITIALIZED), 3 (SESSION_STARTED) are NOT ended!
        for (int inter : new int[]{1, 2, 3}) {
            reset(true);
            publishSession(A, IDA);
            publishSession(B, IDB);
            DanpungProjectionOwner.finalized(cp, 1); // A retires
            drain();
            dipo.connectStatusOverride = inter;
            DanpungProjectionOwner.finalized(cp, 1); // duplicate A while intermediate state
            advance(1000);                           // exhausts all 3 bounded rechecks
            check(!owner().has(DanpungProjectionOwner.FINALIZED) && recheckGeneration() == -1L
                    && countEvent("B/0=4") == 0 && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                    "#1c intermediate state " + inter + " never kills B");
        }

        // 1d. Confirmed B end (0 = IAP2DISCONNECTED and 5 = SESSION_FINALIZED):
        //     both direct on finalized(1) AND after transient -1 on recheck #2 -> B finalized exactly 1x!
        for (int endCode : new int[]{0, 5}) {
            // Direct confirmed end on initial lookup
            reset(true);
            publishSession(A, IDA);
            publishSession(B, IDB);
            DanpungProjectionOwner.finalized(cp, 1); // A retires
            drain();
            dipo.connectStatusOverride = endCode;
            DanpungProjectionOwner.finalized(cp, 1); // confirmed ended immediately!
            drain();
            check(owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 1
                    && DanpungClimate.finalizedCalls == 1 && DanpungTheme.channelEndCalls == 1,
                    "#1d direct confirmed end=" + endCode + " finalizes B 1x: " + pp.events);

            // Transient -1 on initial & attempt 1, then confirmed endCode on attempt 2 (+250ms)
            reset(true);
            publishSession(A, IDA);
            publishSession(B, IDB);
            DanpungProjectionOwner.finalized(cp, 1); // A retires
            drain();
            dipo.connectStatusOverride = -1;
            DanpungProjectionOwner.finalized(cp, 1); // initial -1
            drain();                                 // attempt 1: -1 -> schedules +250ms
            check(!owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 0, "#1d attempt 1 -1 preserves B");
            dipo.connectStatusOverride = endCode;
            advance(250);                            // attempt 2: confirmed endCode!
            check(owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 1
                    && DanpungClimate.finalizedCalls == 1 && DanpungTheme.channelEndCalls == 1,
                    "#1d recheck attempt 2 confirmed end=" + endCode + " finalizes B 1x: " + pp.events);
            advance(2000);
            check(countEvent("B/0=4") == 1 && DanpungClimate.finalizedCalls == 1 && DanpungTheme.channelEndCalls == 1,
                    "#1d confirmed end=" + endCode + " stays 1x");
        }

        // 1e. Late unattributed A status(ctx, 5) during B while lookup is 4, -1, or intermediate 1/2/3 -> B close = 0!
        for (int liveOrUnknown : new int[]{4, -1, 1, 2, 3}) {
            reset(true);
            publishSession(A, IDA);
            publishSession(B, IDB);
            DanpungProjectionOwner.finalized(cp, 1); // A retires
            drain();
            dipo.connectStatusOverride = liveOrUnknown;
            DanpungProjectionOwner.finalized(cp, 1); // duplicate A end
            drain();                                 // keeps B (4) or starts bounded recheck (-1/1/2/3)
            DanpungProjectionOwner.status(cp, 5);    // late unattributed A status(5) during B!
            advance(2000);                           // drain all retries
            check(!owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 0
                    && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                    "#1e late A status(5) with lookup=" + liveOrUnknown + " MUST NOT kill B: " + pp.events);
        }

        // 1f. Generation advances from B to C while B's bounded recheck is pending -> stale recheck does 0 work on C!
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        dipo.connectStatusOverride = -1;
        DanpungProjectionOwner.finalized(cp, 1); // duplicate A -> initial -1
        drain();                                 // attempt 1 (-1) schedules delayed recheck for B's generation at +250ms
        check(recheckArmed() && !owner().has(DanpungProjectionOwner.FINALIZED), "#1f B recheck armed at +250ms");
        // Advance to C BEFORE B's +250ms recheck fires!
        dipo.connectStatusOverride = 4;
        publishSession(C, IDC);
        long genC = owner().generation;
        // Even if lookup temporarily returns 0 when B's stale +250ms timer fires, C MUST NOT be touched!
        dipo.connectStatusOverride = 0;
        int callsBeforeStale = dipo.connectStatusCalls;
        advance(250);
        check(owner().generation == genC && !owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("C/0=4") == 0
                && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0
                && dipo.connectStatusCalls == callsBeforeStale,
                "#1f stale B recheck did 0 work after advance to C: calls="
                        + (dipo.connectStatusCalls - callsBeforeStale) + " ev=" + pp.events);
        System.out.println("PASS testConsensus01_ambiguousDuplicateEndAndFailedLookup");
    }

    // ==================== P1: Dual-iPhone A -> B shared DiPOService +0x30 late status(5) ====================
    static void testP1_dualIphoneLateStatus5SharedField30() {
        // (i) A -> B, A retires, A dup finalized sees 4 (and -1, 1, 2, 3), within 3s late A writes 5 to shared +0x30
        //     (dipo.setDiPOConnectStatus(5) + status(cp, 5)) + full queue/timer drain -> B MUST stay alive!
        for (int initLookup : new int[]{4, -1, 1, 2, 3}) {
            reset(true);
            publishSession(A, IDA);
            publishSession(B, IDB);
            DanpungProjectionOwner.controllerAdded(cp, IDB);
            DanpungProjectionOwner.finalized(cp, 1); // A retires -> retiredDuringGen = B.gen
            drain();
            check(countEvent("A/0=4") == 1 && countEvent("B/0=3") == 1 && countEvent("B/0=4") == 0,
                    "P1(i) setup B live initLookup=" + initLookup);
            if (initLookup == 4) {
                dipo.setDiPOConnectStatus(4);
            } else {
                dipo.connectStatusOverride = initLookup;
            }
            DanpungProjectionOwner.finalized(cp, 1); // duplicate A end inside 3s window
            drain();
            // Late A DipoService.ct() writes 5 into shared +0x30 and calls status(cp, 5) within 3s!
            advance(500);
            dipo.connectStatusOverride = -2;
            dipo.setDiPOConnectStatus(5);
            DanpungProjectionOwner.status(cp, 5);
            advance(5000); // drain all queues and timers
            check(dipo.getDiPOConnectStatus() == 5, "P1(i) shared +0x30 reads 5 initLookup=" + initLookup);
            check(!owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 0
                    && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                    "P1(i) late A status(5) on shared +0x30 MUST NOT kill B initLookup=" + initLookup
                            + " ev=" + pp.events + " clim=" + DanpungClimate.finalizedCalls
                            + " th=" + DanpungTheme.channelEndCalls);
        }

        // (i-rev) Reverse order: late A setDiPOConnectStatus(5) + status(cp, 5) arrives BEFORE dup A finalized(cp, 1)
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.controllerAdded(cp, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        advance(200);
        dipo.setDiPOConnectStatus(5);
        DanpungProjectionOwner.status(cp, 5);
        drain();
        DanpungProjectionOwner.finalized(cp, 1); // dup A finalized reads 5 from shared +0x30!
        advance(5000);
        check(dipo.getDiPOConnectStatus() == 5 && !owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 0
                && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                "P1(i-rev) reverse order status(5) then dup finalized MUST NOT kill B: " + pp.events);

        // (ii-a) Subsequent B-attributed end: controllerRemoved(cp, IDB) BEFORE finalized(cp, 1), after P1(i)
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.controllerAdded(cp, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        dipo.setDiPOConnectStatus(4);
        DanpungProjectionOwner.finalized(cp, 1); // dup A held
        drain();
        advance(400);
        dipo.setDiPOConnectStatus(5);
        DanpungProjectionOwner.status(cp, 5);
        advance(500);
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 0, "P1(ii-a) B still alive before real B end");
        // Now B genuinely disconnects: controllerRemoved -> finalized -> duplicate finalized + status(5) + timers
        DanpungProjectionOwner.controllerRemoved(cp, IDB);
        DanpungProjectionOwner.finalized(cp, 1);
        DanpungProjectionOwner.finalized(cp, 1);
        DanpungProjectionOwner.status(cp, 5);
        advance(5000);
        check(owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 1
                && DanpungClimate.finalizedCalls == 1 && DanpungTheme.channelEndCalls == 1,
                "P1(ii-a) controllerRemoved then finalized closes B 1x: ev=" + pp.events
                        + " clim=" + DanpungClimate.finalizedCalls + " th=" + DanpungTheme.channelEndCalls);

        // (ii-b) Subsequent B-attributed end: finalized(cp, 1) BEFORE controllerRemoved(cp, IDB) (within 3s)
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.controllerAdded(cp, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        dipo.setDiPOConnectStatus(4);
        advance(300);
        DanpungProjectionOwner.finalized(cp, 1); // B finalized arrives before controllerRemoved(IDB)
        drain();
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 0, "P1(ii-b) held until B attribution arrives");
        DanpungProjectionOwner.controllerRemoved(cp, IDB); // B attribution wakes held finalize!
        DanpungProjectionOwner.finalized(cp, 1);           // duplicate finalized
        dipo.setDiPOConnectStatus(5);
        DanpungProjectionOwner.status(cp, 5);
        advance(5000);
        check(owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 1
                && DanpungClimate.finalizedCalls == 1 && DanpungTheme.channelEndCalls == 1,
                "P1(ii-b) finalized then controllerRemoved closes B 1x: ev=" + pp.events
                        + " clim=" + DanpungClimate.finalizedCalls + " th=" + DanpungTheme.channelEndCalls);

        // (ii-c) Subsequent B-attributed end via onSppDownDetach(B) after held finalized(cp, 1)
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.controllerAdded(cp, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        dipo.setDiPOConnectStatus(4);
        advance(300);
        DanpungProjectionOwner.finalized(cp, 1); // held
        drain();
        DanpungProjectionOwner.onSppDownDetach(B); // B address attribution wakes held finalize!
        dipo.setDiPOConnectStatus(5);
        DanpungProjectionOwner.status(cp, 5);
        DanpungProjectionOwner.finalized(cp, 1);
        advance(5000);
        check(owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 1
                && DanpungClimate.finalizedCalls == 1 && DanpungTheme.channelEndCalls == 1,
                "P1(ii-c) onSppDownDetach(B) closes B 1x: ev=" + pp.events);

        // (ii-d) Subsequent B-attributed end via explicit disconnectPP(B) after P1(i)
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.controllerAdded(cp, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        dipo.setDiPOConnectStatus(4);
        DanpungProjectionOwner.finalized(cp, 1); // dup A held
        drain();
        dipo.setDiPOConnectStatus(5);
        DanpungProjectionOwner.status(cp, 5);
        advance(400);
        check(!owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 0, "P1(ii-d) B alive before disconnectPP(B)");
        DanpungProjectionOwner.actions.disconnectPP(1, B, IDB, 1);
        drain();
        DanpungProjectionOwner.finalized(cp, 1);
        DanpungProjectionOwner.finalized(cp, 1);
        advance(5000);
        check(owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("B/0=4") == 1
                && DanpungClimate.finalizedCalls == 1 && DanpungTheme.channelEndCalls == 1,
                "P1(ii-d) disconnectPP(B) closes B 1x: ev=" + pp.events
                        + " clim=" + DanpungClimate.finalizedCalls + " th=" + DanpungTheme.channelEndCalls);

        // (iii) B -> C generation advance before stale timers fire -> 0 effect on C
        reset(true);
        publishSession(A, IDA);
        publishSession(B, IDB);
        DanpungProjectionOwner.controllerAdded(cp, IDB);
        DanpungProjectionOwner.finalized(cp, 1); // A retires
        drain();
        dipo.connectStatusOverride = -1;
        DanpungProjectionOwner.finalized(cp, 1); // dup A -> arms B recheck timer at +250ms
        drain();
        check(recheckArmed() && !owner().has(DanpungProjectionOwner.FINALIZED), "P1(iii) B recheck armed");
        dipo.connectStatusOverride = -2;
        dipo.setDiPOConnectStatus(5);
        DanpungProjectionOwner.status(cp, 5);
        // Advance to C BEFORE B's +250ms timer fires!
        dipo.setDiPOConnectStatus(4);
        publishSession(C, IDC);
        DanpungProjectionOwner.controllerAdded(cp, IDC);
        long genC = owner().generation;
        dipo.setDiPOConnectStatus(5);
        advance(5000); // all stale B timers fire while +0x30 == 5
        check(owner().generation == genC && !owner().has(DanpungProjectionOwner.FINALIZED) && countEvent("C/0=4") == 0
                && DanpungClimate.finalizedCalls == 0 && DanpungTheme.channelEndCalls == 0,
                "P1(iii) stale B timers have 0 effect on C: ev=" + pp.events);
        System.out.println("PASS testP1_dualIphoneLateStatus5SharedField30");
    }

    static void testKeepBtDefaultOffAndExplicitOn() {
        reset(false);
        check(!DanpungProjectionOwner.BtRetention.RETAIN_BT, "no BT override hook in either build tier");
        for (String legacy : new String[] {"", "0", "1", "on", "true", "invalid"}) {
            SystemProperties.set("persist.danpung.cp.keepbt", legacy);
            Bridge.sCpWireless = true;
            check(!DanpungProjectionOwner.BtRetention.keep(), "live wireless, legacy value " + legacy);
            Bridge.sCpWireless = false;
            DanpungProjectionOwner.BtRetention.wirelessEndNs = System.nanoTime();
            check(!DanpungProjectionOwner.BtRetention.keep(), "wireless tail, legacy value " + legacy);
            Bridge.sUsb = true;
            check(!DanpungProjectionOwner.BtRetention.keep(), "USB, legacy value " + legacy);
            Bridge.sUsb = false;
        }
        // Positive and negative boundaries of the optional build policy.
        check(DanpungProjectionOwner.BtRetention.eligible(true, false, -1, 0), "wireless");
        check(DanpungProjectionOwner.BtRetention.eligible(false, false, 2, 5000000002L), "5 second tail");
        check(!DanpungProjectionOwner.BtRetention.eligible(false, false, 2, 5000000003L), "expired");
        check(!DanpungProjectionOwner.BtRetention.eligible(false, true, 2, 3), "wired overrides tail");
        check(!DanpungProjectionOwner.BtRetention.eligible(false, false, 2, 1), "clock rollback");
        check(!DanpungProjectionOwner.BtRetention.eligible(false, false, -1, 1), "no previous session");
        System.out.println("PASS testKeepBtDefaultOffAndExplicitOn");
    }

    static void testPreSessionThemeHooks() throws Exception {
        reset(true);
        DanpungProjectionOwner ow = owner();

        // 1. cpAllowAutoEnterInit notifies wireless bootstrap only when !Bridge.sUsb
        Bridge.sUsb = true;
        DanpungProjectionOwner.cpAllowAutoEnterInit(cp);
        check(DanpungTheme.noteWirelessBootstrapCalls == 0, "USB auto-enter must not note wireless bootstrap");
        Bridge.sUsb = false;
        DanpungProjectionOwner.cpAllowAutoEnterInit(cp);
        check(DanpungTheme.noteWirelessBootstrapCalls == 1, "wireless auto-enter notes wireless bootstrap");

        // 2. Explicit disconnect before native session created cancels pre-session guard episode
        DanpungProjectionOwner.Peer peer = new DanpungProjectionOwner.Peer(A, IDA, "02:00:00:00:00:01", "PhoneA", 0, 1L);
        ow.generation = 1L;
        ow.explicitConnect = peer;
        check(!ow.has(DanpungProjectionOwner.SEEN), "fixture has no native session");
        ow.disconnect(1L, peer, DanpungProjectionOwner.WHY_REQUESTED);
        check(DanpungTheme.cancelPreSessionCalls == 1, "uncreated explicit disconnect calls cancelPreSession");

        // 3. Explicit connect watchdog expire() notifies theme worker promptly
        DanpungProjectionOwner.Peer peer2 = new DanpungProjectionOwner.Peer(B, IDB, "02:00:00:00:00:02", "PhoneB", 0, 2L, false);
        ow.generation = 2L;
        ow.explicitConnect = peer2;
        check(!ow.has(DanpungProjectionOwner.SEEN), "fixture has no native session");
        ow.expire(2L, peer2);
        check(DanpungTheme.noteWirelessBootstrapCalls == 2, "uncreated explicit expire calls noteWirelessBootstrap");
        System.out.println("PASS testPreSessionThemeHooks");
    }

    static int countDetachBroadcasts() {
        int n = 0;
        for (int i = 0; i < cp.broadcasts.size(); i++) {
            if ("com.ev6.cpwl.BT_DETACHED".equals(cp.broadcasts.get(i).action)) n++;
        }
        return n;
    }

    static void test28_halfOpenComp4ThemeBootstrapRecovery() throws Exception {
        reset(true);
        for(int status:new int[]{0,1,5,6,7,10,255}) {
            DanpungProjectionOwner.aaStatusOverride=status;
            check(DanpungProjectionOwner.isAaProjectionActive()==(status>=6),
                    "AA projection status on the DiPO rail: "+status);
        }
        StringBuilder leaked=new StringBuilder();
        for(int fault=0;fault<2;fault++) {
            reset(true);
            Bridge.sSession=true;Bridge.sAddr=A;
            DanpungProjectionOwner.bootstrap(A);
            advance(3000);
            DanpungProjectionOwner.onThemeBootstrapFailed(fault==1);
            Bridge.sAddr=B;
            DanpungProjectionOwner.bootstrap(B);
            advance(3000);
            if(countDetachBroadcasts()!=0||!Bridge.sSession||owner().has(DanpungProjectionOwner.ATTACH_ENDED))
                leaked.append(" stale theme ").append(fault);
        }
        for(final int fault:new int[]{0,1,2}) {
            reset(true);
            DanpungProjectionOwner.aaStatusOverride=6;
            DanpungTheme.duringCancel=new Runnable() { public void run() {
                if(fault==0)Bridge.sUsb=true;
                if(fault==1)DanpungProjectionOwner.created(cp);
                if(fault==2)DanpungProjectionOwner.aaStatusOverride=0;
            }};
            publishSession(A,IDA);
            check(DanpungTheme.duringCancel==null,"exercised cancel callback");
            if(cp.disconnects!=0)leaked.append(" stale abort ").append(fault);
        }
        check(leaked.length()==0,"stale bootstrap work:"+leaked);

        // (i-a) Strike #2 on half-open comp=4 (< 15s, learned peer): detaches BT_DETACHED, clears sSession,
        // and immediate <15s learned retry re-attaches comp=4 via Bridge.onSppUp (WITHOUT Feature 80).
        reset(true);
        DanpungProjectionOwner ow = owner();
        // Learn peer A via a prior completed session so A is in ow.known
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 5);
        drain();

        // Simulate half-open comp=4 iAP2 attach for A (0x4301 failed pre-SETUP: createdSeen=false, nativeStarted=false)
        cp.broadcasts.clear();
        Bridge.sppUps.clear();
        Bridge.sBtcm.sppUp.add(A);
        Bridge.sSession = true;
        Bridge.sAddr = A;
        Bridge.sCpClient = false;
        Bridge.sCpWireless = false;
        Bridge.sUsb = false;
        DanpungProjectionOwner.bootstrap(A);
        advance(3000L); // < 15s ATTACH_YOUNG_NS

        // Strike #2 trips health guard -> async onThemeBootstrapFailed(true)
        DanpungProjectionOwner.onThemeBootstrapFailed(true);
        drain();
        check(countDetachBroadcasts() == 1, "Strike #2 must send BT_DETACHED for half-open comp=4");
        check(!Bridge.sSession && ow.has(DanpungProjectionOwner.ATTACH_ENDED), "Strike #2 must clear Bridge.sSession and mark attachEnded");

        // User retries learned peer A at +4s (< 15s): connectCarPlay fails -> bootstrapOnce() re-attaches via onSppUp!
        advance(1000L);
        cp.connectResult = CarPlayReturn.NOT_FOUND;
        ow.connectPP(1, A, IDA, 1);
        drain();
        check(Bridge.sppUps.contains(A), "Learned <15s retry after Strike #2 must call Bridge.onSppUp(A): " + Bridge.sppUps);

        // Even if racing onIap2Connected(4) set Bridge.sSession back to true while attachEnded==true,
        // <15s learned retry sees young && own && ended -> sends BT_DETACHED -> resume() calls onSppUp(A)!
        reset(true);
        ow = owner();
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        dipo.active = false;
        DanpungProjectionOwner.status(cp, 5);
        drain();
        cp.broadcasts.clear();
        Bridge.sppUps.clear();
        Bridge.sBtcm.sppUp.add(A);
        Bridge.sSession = true;
        Bridge.sAddr = A;
        DanpungProjectionOwner.bootstrap(A);
        advance(3000L);
        DanpungProjectionOwner.onThemeBootstrapFailed(true);
        drain();
        Bridge.sSession = true; // simulate racing onIap2Connected(4)
        cp.broadcasts.clear();
        cp.connectResult = CarPlayReturn.NOT_FOUND;
        ow.connectPP(1, A, IDA, 1);
        drain();
        check(countDetachBroadcasts() == 1, "Racing sSession + attachEnded on <15s learned retry must detach");
        Bridge.sSession = false;
        advance(1000L);
        check(Bridge.sppUps.contains(A), "resume() after detach on learned retry calls Bridge.onSppUp(A)");

        // (i-b) Strike #2 on half-open comp=4 (< 15s, UNLEARNED same-peer A): detaches & allows immediate retry
        reset(true);
        ow = owner();
        Bridge.sBtcm.sppUp.add(A);
        Bridge.sSession = true;
        Bridge.sAddr = A;
        DanpungProjectionOwner.bootstrap(A);
        advance(3000L);
        DanpungProjectionOwner.onThemeBootstrapFailed(true);
        drain();
        check(countDetachBroadcasts() == 1 && !Bridge.sSession && ow.has(DanpungProjectionOwner.ATTACH_ENDED), "Strike #2 unlearned detaches comp=4");
        Bridge.sppUps.clear();
        ow.connectPP(1, A, "", 1);
        drain();
        check(!Bridge.sSession && Bridge.sppUps.contains(A), "Unlearned <15s retry after Strike #2 calls Bridge.onSppUp(A) with sSession=false");

        // (ii-a) Strike #1 pre-SETUP failure on UNLEARNED same-peer at +7s (< 15s): detaches half-open comp=4 so user retry works!
        reset(true);
        ow = owner();
        Bridge.sBtcm.sppUp.add(A);
        Bridge.sSession = true;
        Bridge.sAddr = A;
        DanpungProjectionOwner.bootstrap(A);
        advance(7000L); // >= 2s min age, < 15s ATTACH_YOUNG_NS
        DanpungProjectionOwner.onThemeBootstrapFailed(false);
        drain();
        check(countDetachBroadcasts() == 1 && !Bridge.sSession && ow.has(DanpungProjectionOwner.ATTACH_ENDED), "Strike #1 at +7s detaches half-open comp=4");
        Bridge.sppUps.clear();
        ow.connectPP(1, A, "", 1);
        drain();
        check(!Bridge.sSession && Bridge.sppUps.contains(A), "Unlearned +7s retry after Strike #1 re-attaches via onSppUp(A)");

        // (ii-b) Unlearned same-peer with Bridge.sSession still true (either attachEnded==true OR stale >= 15s):
        // connect() detaches comp=4, resume() waits/forces sSession=false and calls Bridge.onSppUp(A) instead of no-oping!
        reset(true);
        ow = owner();
        Bridge.sBtcm.sppUp.add(A);
        Bridge.sSession = true;
        Bridge.sAddr = A;
        DanpungProjectionOwner.bootstrap(A);
        advance(16000L); // >= 15s ATTACH_YOUNG_NS (stale half-open comp=4)
        cp.broadcasts.clear();
        Bridge.sppUps.clear();
        ow.connectPP(1, A, "", 1);
        drain();
        check(countDetachBroadcasts() == 1, "Stale >=15s unlearned same-peer connect() must send BT_DETACHED");
        check(Bridge.sppUps.isEmpty(), "Must wait for detach before calling onSppUp while sSession=true");
        // Even if iAP2 does NOT clear sSession, resume() retries 8->9->10 and forces sSession=false + calls onSppUp(A)!
        advance(3000L);
        check(!Bridge.sSession && Bridge.sppUps.contains(A), "resume() clears stale same-peer sSession and calls onSppUp(A)");

        // (iii) Safety guard: live wireless CarPlay session MUST NEVER be detached by onThemeBootstrapFailed
        reset(true);
        ow = owner();
        Bridge.sSession = true;
        Bridge.sAddr = A;
        publishSession(A, IDA);
        cp.broadcasts.clear();
        DanpungProjectionOwner.onThemeBootstrapFailed(true);
        drain();
        check(countDetachBroadcasts() == 0 && Bridge.sSession, "Live CarPlay session must NOT be detached by onThemeBootstrapFailed");
        System.out.println("PASS test28_halfOpenComp4ThemeBootstrapRecovery");
    }

    static void testNowPlayingWirelessSubscription() {
        for (boolean themeOn : new boolean[]{true, false}) {
            reset(themeOn);
            int[] starts = {0};
            Bridge.sIap2 = () -> { starts[0]++; return true; };
            Bridge.sSession = true;
            Bridge.sAddr = A;
            publishSession(A, IDA);
            advance(500L);
            check(starts[0] == 1, "published component 4 starts the media subscription");
            Bridge.sCpClient = true;
            DanpungProjectionOwner.callIdentified(0);
            advance(500L);
            check(starts[0] == 2, "component 5 re-arms media subscription on new Iap2Service.mHandleIap2");
            DanpungProjectionOwner.hudPhoneTitle(new Object(), "cached", 1);
            advance(5000L);
            check(starts[0] == 3, "successful comp=5 binder without phone metadata retries once (stale comp=4 retry dropped)");
            DanpungProjectionOwner.hudPhoneTitle(new Object(), "phone title", 2);
            advance(12000L);
            check(starts[0] == 3, "phone metadata suppresses any remaining retry");
        }

        reset(false);
        int[] starts = {0};
        Bridge.sIap2 = () -> { starts[0]++; return true; };
        Bridge.sCpClient = true;
        DanpungProjectionOwner.callIdentified(0);
        DipoService.at.jo = true;
        advance(500L);
        check(starts[0] == 0, "finished stock session suppresses the pending request");
        DipoService.at.jo = false;
        Bridge.sUsb = true;
        advance(500L);
        check(starts[0] == 0, "wireless retry cannot subscribe on a wired connection");
    }

    static Thread[] bindHudWorkers() {
        Thread down = new Thread(), up = new Thread();
        DanpungProjectionOwner.hudConsumerWorker(down, cp, 3, true, 3);
        DanpungProjectionOwner.hudConsumerWorker(up, cp, 3, false, 3);
        return new Thread[]{down, up};
    }
    static Thread[] requestHudNext(Object service) {
        DanpungProjectionOwner.hudNextBegin(service, "old");
        Thread[] workers = bindHudWorkers();
        DanpungProjectionOwner.hudNextEnd(service, true);
        return workers;
    }
    static void hudResults(Thread[] workers, int press, int release) {
        DanpungProjectionOwner.hudConsumerResult(workers[0], press);
        DanpungProjectionOwner.hudConsumerResult(workers[1], release);
    }
    static void testRemoteNextHud() throws Exception {
        Object service = new Object();
        reset(true);
        publishSession(A, IDA);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "automatic", 2), "natural change");
        hudResults(bindHudWorkers(), 0, 0);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "physical", 2), "standalone consumer key");
        DanpungProjectionOwner.hudNextBegin(service, "");
        hudResults(bindHudWorkers(), 0, 0);
        DanpungProjectionOwner.hudNextEnd(service, true);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "first", 2), "first title without baseline");
        Thread[] workers = requestHudNext(service);
        hudResults(workers, 0, 0);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "other", 1), "head unit metadata");
        check(!DanpungProjectionOwner.hudPhoneTitle(new Object(), "other", 2), "other service");
        check(DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "accepted remote single NEXT");
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "another", 2), "one title only");
        hudResults(requestHudNext(service), 0, 0);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "old", 2), "same non-empty track");
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "natural", 2), "same non-empty title consumes marker");
        for (String transientEmpty : new String[]{"", null}) {
            hudResults(requestHudNext(service), 0, 0);
            check(!DanpungProjectionOwner.hudPhoneTitle(service, transientEmpty, 2), "transient empty returns false");
            check(DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "transient empty preserves manual-skip marker");
            check(!DanpungProjectionOwner.hudPhoneTitle(service, "another", 2), "non-empty title consumes marker");
        }
        hudResults(requestHudNext(service), 0, 0);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "", 2), "transient empty before same title");
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "old", 2), "same title after blank still false and consumes");
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "natural", 2), "consumed after same title");
        for (boolean failureOnDown : new boolean[]{false, true}) {
            hudResults(requestHudNext(service), failureOnDown ? 15 : 0, failureOnDown ? 0 : 15);
            check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "failed native consumer result");
        }
        DanpungProjectionOwner.hudNextBegin(service, "old");
        DanpungProjectionOwner.hudNextEnd(service, true);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "sender returned without dispatch");
        DanpungProjectionOwner.hudNextBegin(service, "old");
        workers = bindHudWorkers();
        DanpungProjectionOwner.hudNextEnd(service, false);
        hudResults(workers, 0, 0);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "OEM send exception");
        workers = requestHudNext(service);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "thread creation alone");
        hudResults(workers, 0, 0);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "natural", 2), "no spill after early title");

        for (int first : new int[]{0, 1}) {
            workers = requestHudNext(service);
            DanpungProjectionOwner.hudConsumerResult(workers[first], 0);
            check(!DanpungProjectionOwner.hudPhoneTitle(service, "early", 2), "title before both results");
            DanpungProjectionOwner.hudConsumerResult(workers[1-first], 0);
            check(!DanpungProjectionOwner.hudPhoneTitle(service, "natural", 2), "late result cannot arm");
        }
        DanpungProjectionOwner.hudNextBegin(service, "old");
        workers = bindHudWorkers();
        DanpungProjectionOwner.hudConsumerResult(workers[1], 0);
        DanpungProjectionOwner.hudConsumerResult(workers[0], 0);
        check(DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "reverse JNI order before sender returns");
        DanpungProjectionOwner.hudNextEnd(service, true);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "natural", 2), "sender cannot rearm");
        DanpungProjectionOwner.hudNextBegin(service, "old");
        Thread other = new Thread(() -> bindHudWorkers());
        other.start(); other.join();
        DanpungProjectionOwner.hudNextEnd(service, true);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "wrong dispatch thread");
        hudResults(requestHudNext(service), 0, 0);
        DanpungProjectionOwner.hudConsumerWorker(new Thread(), cp, 4, true, 3);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "another key supersedes NEXT");
        Thread[] old = requestHudNext(service);
        requestHudNext(service);
        hudResults(old, 0, 0);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "old workers cannot confirm new command");
        hudResults(requestHudNext(service), 0, 0);
        advance(2000);
        check(DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "last admissible millisecond");
        hudResults(requestHudNext(service), 0, 0);
        advance(2001);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "late natural title");
        old = requestHudNext(service);
        publishSession(B, IDB);
        hudResults(old, 0, 0);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "wireless session changed");
        Bridge.sUsb = true;
        hudResults(requestHudNext(service), 0, 0);
        check(!DanpungProjectionOwner.hudPhoneTitle(service, "new", 2), "USB transport");
    }

    static void testRouteSubscriptionRetry() throws Exception {
        reset(true);
        check(DanpungProjectionOwner.routeRequest() == null, "route before wireless start");
        publishSession(A, IDA);
        Object ticket = DanpungProjectionOwner.routeRequest();
        check(ticket != null, "active wireless route");
        check(!DanpungProjectionOwner.routeReply(ticket, true, false), "accepted OEM request");
        check(!DanpungProjectionOwner.routeReply(null, false, false), "no route ticket");
        check(DanpungProjectionOwner.routeReply(ticket, false, false), "OEM explicitly returned false");
        check(!DanpungProjectionOwner.routeReply(ticket, false, true), "retry failure stops");
        check(!DanpungProjectionOwner.routeReply(DanpungProjectionOwner.routeRequest(), false, false),
                "one retry across requests for the same generation");
        publishSession(B, IDB);
        check(!DanpungProjectionOwner.routeReply(ticket, false, false), "old route decision");
        ticket = DanpungProjectionOwner.routeRequest();
        check(DanpungProjectionOwner.routeReply(ticket, false, false), "new wireless generation");
        Bridge.sUsb = true;
        check(DanpungProjectionOwner.routeRequest() == null, "wired request");
        check(!DanpungProjectionOwner.routeReply(ticket, false, false), "switched to wired");
    }

    enum RouteSenderMode { Controller }
    static final class RouteSenderStub {
        final RouteSenderMode ar = RouteSenderMode.Controller;
        final Object ah;
        final Object ac;
        RouteSenderStub(Object out, Object binder) { this.ah = out; this.ac = binder; }
    }

    static void testCurrentWirelessRouteStamp() throws Exception {
        // Standalone (current == null) returns null.
        reset(false);
        DanpungProjectionOwner.current = null;
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == null, "standalone stamp is null");
        check(DanpungProjectionOwner.currentManeuverStamp() == null, "no maneuver dispatch");
        check(!DanpungProjectionOwner.isRejectedRouteStamp(null), "null stamp is not rejected");

        // Wireless session before any route subscription returns non-null NO_ACTIVE_SUBSCRIPTION sentinel.
        reset(false);
        publishSession(A, IDA);
        Object noSubStamp = DanpungProjectionOwner.currentWirelessRouteStamp();
        check(noSubStamp != null, "pre-subscription wireless stamp must be non-null sentinel");
        check(DanpungProjectionOwner.isRejectedRouteStamp(noSubStamp), "sentinel is rejected stamp");

        // Active accepted wireless route subscription returns that exact RouteTicket (distinct from sentinel).
        Object sender = new Object();
        Object binder = new Object();
        String[] comps = new String[]{"RouteGuidanceComponent7"};
        Object t1 = DanpungProjectionOwner.routeRequest(sender, binder, comps, true, false);
        check(t1 != null, "t1 created");
        // Requested but not yet accepted -> still sentinel.
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == noSubStamp, "unaccepted subscription returns sentinel");
        check(!DanpungProjectionOwner.routeReply(t1, true, false), "t1 accepted");
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == t1, "accepted t1 returned as stamp");
        check(!DanpungProjectionOwner.isRejectedRouteStamp(t1), "live ticket is not rejected stamp");

        // Renewed subscription returns a distinct RouteTicket t2 != t1.
        Object t2 = DanpungProjectionOwner.routeRequest(sender, binder, comps, true, false);
        check(t2 != null && t2 != t1, "t2 created");
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == noSubStamp, "pending renewal returns sentinel");
        check(!DanpungProjectionOwner.routeReply(t2, true, false), "t2 accepted");
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == t2, "accepted t2 returned as stamp");

        // Direct 0x5202 envelope timestamp gate: pre-accept 0x5202 is rejected without poisoning post-accept packets.
        android.os.Handler rh = new android.os.Handler();
        Object outObj = new Object();
        Object msgObj = new Object();
        RouteSenderStub sender3 = new RouteSenderStub(outObj, binder);
        android.os.SystemClock.T = 50000L;
        Object t3 = DanpungProjectionOwner.routeRequest(sender3, binder, comps, true, false);
        check(t3 != null && !DanpungProjectionOwner.routeReply(t3, true, false), "t3 accepted");
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == t3, "t3 initially live");
        android.os.Message preEv = new android.os.Message();
        preEv.when = 50000L; // == acceptedUptime -> rejected
        DanpungProjectionOwner.maneuverInput(rh, outObj, msgObj, preEv);
        check(!DanpungProjectionOwner.maneuverApproved(outObj, msgObj), "pre-accept 0x5202 rejected");
        check(DanpungProjectionOwner.currentManeuverStamp() == noSubStamp, "rejected maneuver stamp");
        check(DanpungProjectionOwner.isRejectedRouteStamp(DanpungProjectionOwner.currentWirelessRouteStamp()),
                "pre-accept 0x5202 exposes rejected stamp during dispatch");
        DanpungProjectionOwner.clearManeuverMessageToken(outObj, msgObj);
        check(DanpungProjectionOwner.maneuverApproved(outObj, msgObj), "cleared 0x5202 dispatch defaults approved");
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == t3, "cleared pre-accept 0x5202 restores live ticket");

        // Post-accept 0x5202 is approved directly even without any intervening 0x5201 packet.
        android.os.Message postEv = new android.os.Message();
        postEv.when = 50001L; // > acceptedUptime -> approved
        DanpungProjectionOwner.maneuverInput(rh, outObj, msgObj, postEv);
        check(DanpungProjectionOwner.maneuverApproved(outObj, msgObj), "post-accept 0x5202 approved");
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == t3, "post-accept 0x5202 exposes live ticket");
        check(DanpungProjectionOwner.currentManeuverStamp() == t3, "approved maneuver stamped with ticket");
        // u.d can throw before the after-hook. The next route must end that dispatch.
        // Pre-accept 0x5201 is rejected on its own dispatch without poisoning currentWirelessRouteStamp afterwards.
        DanpungProjectionOwner.routeInput(rh, outObj, msgObj, preEv);
        check(DanpungProjectionOwner.currentManeuverStamp() == null, "routeInput discards interrupted maneuver");
        check(Boolean.FALSE.equals(DanpungProjectionOwner.routeMessageToken(outObj, msgObj)), "pre-accept 0x5201 rejected");
        DanpungProjectionOwner.clearRouteMessageToken(outObj, msgObj);
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == t3, "post-clear 0x5201 keeps live ticket");

        // Cancellation on another thread cannot remove this thread's dispatch.
        DanpungProjectionOwner.maneuverInput(rh, outObj, msgObj, postEv);
        final Object oldSender = sender3;
        Thread stop = new Thread(new Runnable() {
            public void run() { DanpungProjectionOwner.routeStopped(oldSender); }
        });
        stop.start(); stop.join();
        check(DanpungProjectionOwner.currentManeuverStamp() == noSubStamp
                && DanpungProjectionOwner.currentWirelessRouteStamp() == noSubStamp
                && !DanpungProjectionOwner.maneuverApproved(outObj, msgObj), "dequeued maneuver retired across threads");
        DanpungProjectionOwner.clearManeuverMessageToken(outObj, msgObj);

        // routeStopped returns sentinel again.
        DanpungProjectionOwner.routeStopped(sender3);
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == noSubStamp, "stopped subscription returns sentinel");

        // Wired mode returns null stamp and approves both routeInput and maneuverInput.
        Bridge.sUsb = true;
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == null, "wired mode stamp is null");
        DanpungProjectionOwner.maneuverInput(rh, outObj, msgObj, preEv);
        check(DanpungProjectionOwner.maneuverApproved(outObj, msgObj), "wired maneuverInput approved");
        check(DanpungProjectionOwner.currentWirelessRouteStamp() == null
                && DanpungProjectionOwner.currentManeuverStamp() == null, "wired maneuverInput stamp is null");
        final Object wiredOut = outObj;
        final android.os.Message wiredEvent = postEv;
        final boolean[] approved = {false};
        Runnable swapQueue = new Runnable() {
            public void run() {
                Object next = new Object();
                DanpungProjectionOwner.maneuverInput(new Handler(),wiredOut,next,wiredEvent);
                approved[0]=DanpungProjectionOwner.maneuverApproved(wiredOut,next);
                DanpungProjectionOwner.clearManeuverMessageToken(wiredOut,next);
            }
        };
        Thread swap = new Thread(swapQueue);
        swap.start();swap.join();
        check(approved[0]&&!DanpungProjectionOwner.maneuverApproved(outObj,msgObj),
                "dequeued wired maneuver survives a queue change in the same generation");
        DanpungProjectionOwner.clearManeuverMessageToken(outObj, msgObj);
        Object liveSignal = Integer.valueOf(2); // Active route in the counting turn sink.
        DanpungProjectionOwner.routeInput(rh, outObj, liveSignal, postEv);
        check(DanpungProjectionOwner.routeDispatchMessage(outObj) == liveSignal, "wired routeInput exposes dispatchMsg");
        Object wiredTok = DanpungProjectionOwner.routeMessageToken(outObj, liveSignal);
        check(wiredTok instanceof Long, "wired routeMessageToken returns Long gen");
        check(DanpungProjectionOwner.routeTokenValid(outObj,wiredTok),"wired token current");
        approved[0]=false;
        swap=new Thread(swapQueue);
        swap.start();swap.join();
        check(approved[0]&&!DanpungProjectionOwner.routeTokenValid(outObj,wiredTok)
                && !DanpungProjectionOwner.routeApproved(outObj,liveSignal)
                && Boolean.FALSE.equals(DanpungProjectionOwner.routeMessageToken(outObj,liveSignal)),
                "wired route must not outlive the Handler that received it");
        DanpungProjectionOwner.clearRouteMessageToken(outObj, liveSignal);
        check(DanpungProjectionOwner.routeDispatchMessage(outObj) == null, "clearRouteMessageToken clears wired dispatch");
        Bridge.sUsb = false;
        System.out.println("PASS test33_currentWirelessRouteStamp");
    }

    static void testInitialNightModeLifecycle() {
        reset(false);
        Object svcA = new Object();
        Object svcB = new Object();
        check(!DanpungProjectionOwner.consumeInitialNightMode(null), "null service must be false");
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "before activation must be false");

        // 1. Real DipoService.W(I)V ordering: cpPrepareInitialNightMode -> sync onDimChanged -> +10ms dup -> cpAutoActivated.
        DanpungProjectionOwner.cpPrepareInitialNightMode(svcA);
        check(DanpungProjectionOwner.consumeInitialNightMode(svcA), "sync onDimChanged in W(I)V consumes 1x");
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "+10ms addListener duplicate must be false");
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcB), "other service must be false");
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "end-of-W cpAutoActivated must NOT re-arm after pre-arm");
        // Mid-session W(I)V :cond_340 ("dipoActivated() already started") jumps straight to cpAutoActivated -> sameSession MUST NOT re-arm!
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "mid-session sameSession cpAutoActivated must NOT re-arm");

        // 2. W(I)V with gy==null (no sync onDimChanged before cpAutoActivated) keeps pending until 1st callback.
        DanpungProjectionOwner.cpAutoFinalized(svcA);
        DanpungProjectionOwner.cpPrepareInitialNightMode(svcA);
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        check(DanpungProjectionOwner.consumeInitialNightMode(svcA), "late 1st setNightMode consumes 1x");
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "2nd setNightMode returns false");
        // Mid-session repeat after gy==null path must also NOT re-arm.
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "sameSession after gy==null path must NOT re-arm");

        // 3. Direct cpAutoActivated (without cpPrepareInitialNightMode) on a fresh session arms 1x, cleared by cpAutoFinalized / finalized.
        DanpungProjectionOwner.cpAutoFinalized(svcA);
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        check(DanpungProjectionOwner.consumeInitialNightMode(svcA), "direct cpAutoActivated arms 1x");
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "2nd consume after direct cpAutoActivated is false");

        DanpungProjectionOwner.cpAutoFinalized(svcA);
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        DanpungProjectionOwner.cpAutoFinalized(svcA);
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "cpAutoFinalized clears pending");

        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        DanpungProjectionOwner.finalized(cp, 1);
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "finalized(1) clears pending");

        // Repeated alreadyFinal finalized(cp, 1) also clears pending.
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        DanpungProjectionOwner.finalized(cp, 1);
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "repeated finalized(1) clears pending");

        // 4. Stale wired finalized(cp, 0) during an active wireless CP session MUST NOT clear wireless pending initial night mode!
        reset(false);
        publishSession(A, IDA);
        DanpungProjectionOwner.cpPrepareInitialNightMode(svcA);
        DanpungProjectionOwner.finalized(cp, 0); // stale wired finalize (activeWired == false)
        check(DanpungProjectionOwner.consumeInitialNightMode(svcA), "stale wired finalized(0) must preserve pre-armed wireless night mode");
        DanpungProjectionOwner.cpAutoFinalized(svcA);
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        DanpungProjectionOwner.finalized(cp, 0); // stale wired finalize (activeWired == false)
        check(DanpungProjectionOwner.consumeInitialNightMode(svcA), "stale wired finalized(0) must preserve activated wireless night mode");

        // A platform callback can replace the owner and stop the new session
        // before the first notification has returned to the old finalizer.
        reset(true);
        publishSession(A, IDA);
        cp.disconnectQueue.add(CarPlayReturn.NOT_FOUND);
        DanpungProjectionOwner.actions.disconnectPP(1, A, IDA, 1);
        drain();
        check(owner().stopPeer != null && A.equals(owner().stopPeer.address), "first stop pending");
        final boolean[] issued = {false};
        DanpungClimate.duringFinal = new Runnable() {
            public void run() {
                publishSession(B, IDB);
                cp.disconnectQueue.add(CarPlayReturn.NOT_FOUND);
                DanpungProjectionOwner.actions.disconnectPP(1, B, IDB, 1);
                drain();
                issued[0] = owner().stopPeer != null && B.equals(owner().stopPeer.address);
            }
        };
        DanpungProjectionOwner.finalized(cp, 1);
        check(issued[0], "replacement stop was issued inside the final callback");
        check(owner().stopPeer != null && B.equals(owner().stopPeer.address),
                "old finalizer must not erase replacement stop receipt");
        DanpungProjectionOwner.finalized(cp, 1);
        check(owner().stopPeer == null, "replacement stop cleared by its own final");

        // A duplicate wireless final may arrive after the next USB session starts.
        reset(false);
        publishSession(A, IDA);
        DanpungProjectionOwner.finalized(cp, 1);
        Bridge.sUsb = true;
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.started(cp, 0);
        DanpungProjectionOwner.cpAutoActivated(svcA, 0);
        Object usbQueue = owner().queueToken;
        int climateEnds = DanpungClimate.finalizedCalls;
        DanpungProjectionOwner.finalized(cp, 1);
        check(owner().has(DanpungProjectionOwner.WIRED) && owner().has(DanpungProjectionOwner.SEEN) && !owner().has(DanpungProjectionOwner.FINALIZED)
                && owner().queueToken == usbQueue && DanpungClimate.finalizedCalls == climateEnds,
                "late wireless final must preserve a live USB owner, queue and climate");
        check(DanpungProjectionOwner.consumeInitialNightMode(svcA), "preserve USB night mode");
        Bridge.sUsb = false;
        DanpungProjectionOwner.finalized(cp, 0);
        check(!owner().has(DanpungProjectionOwner.WIRED) && DanpungClimate.finalizedCalls == climateEnds + 1,
                "real USB final still ends the wired session once");

        // Active wired session finalized(cp, 0) (activeWired == true) MUST clear pending initial night mode!
        reset(false);
        Bridge.sUsb = true;
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.started(cp, 0);
        DanpungProjectionOwner.cpAutoActivated(svcA, 0);
        DanpungProjectionOwner.finalized(cp, 0);
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "active wired finalized(0) clears pending");
        Bridge.sUsb = false;

        // 5. stop() / destroyed(cp) MUST clear pending initial night mode (no DipoService Context retention).
        reset(false);
        DanpungProjectionOwner.cpPrepareInitialNightMode(svcA);
        DanpungProjectionOwner.destroyed(cp);
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "destroyed/stop must clear pending initial night mode");

        // 6. Teardown guard clears pending when PROP_CP_STOPPING=1.
        reset(false);
        SystemProperties.set(DanpungProjectionOwner.PROP_CP_STOPPING, "1");
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcA), "teardown cpAutoActivated clears pending");
        SystemProperties.set(DanpungProjectionOwner.PROP_CP_STOPPING, "0");

        // 7. Reconnect re-arms 1x cleanly; retiring old generation finalize does NOT clobber live new session.
        reset(false);
        publishSession(A, IDA);
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(B);
        DanpungProjectionOwner.details(cp, IDB, "02:00:00:00:00:02", "PhoneB", null);
        DanpungProjectionOwner.started(cp, 1);
        DanpungProjectionOwner.cpPrepareInitialNightMode(svcB);
        DanpungProjectionOwner.finalized(cp, 1); // retires A while B stays active
        check(DanpungProjectionOwner.consumeInitialNightMode(svcB), "retiring old session must not clear live B night mode");
        check(!DanpungProjectionOwner.consumeInitialNightMode(svcB), "B consumes only 1x");
        System.out.println("PASS test32_initialNightModeLifecycle");
    }

    /** V040 DipoService shape: every remapped field under its V040 name and declared type. */
    static final class FakeDipoV040 {
        static com.daudio.app.dipo.service.DipoService au;
        boolean jq, hM, gE, iF, gp;
        com.daudio.app.dipo.service.j dZ;
        com.hkmc.mode.ModeManager fJ;
        com.hkmc.pgs.PgsManager fQ;
        com.daudio.app.dipo.f.c gj;
        com.daudio.app.dipo.i.h is;
        com.daudio.app.dipo.i.e ip;
        android.media.AudioManager fL;
        com.daudio.app.dipo.e.b fI;
        com.daudio.app.dipo.service.ao jX;
    }
    /** Same names, but fI is still V039's ModeManager: not V040. */
    static final class FakeDipoV040Shifted {
        static com.daudio.app.dipo.service.DipoService au;
        boolean jq, hM, gE, iF, gp;
        com.daudio.app.dipo.service.j dZ;
        com.hkmc.mode.ModeManager fJ;
        com.hkmc.pgs.PgsManager fQ;
        com.daudio.app.dipo.f.c gj;
        com.daudio.app.dipo.i.h is;
        com.daudio.app.dipo.i.e ip;
        android.media.AudioManager fL;
        com.hkmc.mode.ModeManager fI;
        com.daudio.app.dipo.service.ao jX;
    }
    /** V039 DipoService shape. */
    static final class FakeDipoV039 {
        static com.daudio.app.dipo.service.DipoService at;
        static final Object jq = new Object();
        boolean jo, hK, gD, iD, go;
        com.hkmc.mode.ModeManager fI;
        com.daudio.app.dipo.e.b fH;
    }
    static final class NightService {
        int calls; boolean last, forced;
        private void setNightMode(boolean night) {
            forced = DanpungProjectionOwner.consumeInitialNightMode(this);
            calls++; last = night;
        }
    }
    static final class SenderOnly {
        private com.daudio.app.dipo.e.b sender = new com.daudio.app.dipo.e.b();
    }

    static final class AppearanceService extends android.content.Context {
        int calls;
        boolean lastMapped;
        private com.daudio.app.dipo.e.b sender = new com.daudio.app.dipo.e.b();
        private void setNightMode(boolean car) {
            lastMapped = DanpungProjectionOwner.cpAppearanceNight(this, car);
            DanpungProjectionOwner.consumeInitialNightMode(this);
            calls++;
        }
    }

    static void testPinnedAppearanceBeforeCarCallback() throws Exception {
        reset(true);
        AppearanceService svc = new AppearanceService();
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        try {
            synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
                DanpungProjectionOwner.AppearanceWatch w = DanpungProjectionOwner.appearanceWatch;
                int sends = com.daudio.app.dipo.e.b.calls, pushes = DanpungProjectionOwner.appearancePushes;
                int records = DanpungTheme.publishAppearanceCalls;
                for (String policy : new String[]{"light", "dark", "auto"}) {
                    SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, policy);
                    check(w.poll(), "changed policy queues a push: " + policy);
                    Handler.lastAppearancePush.run();
                    if (!"auto".equals(policy)) {
                        boolean dark = "dark".equals(policy);
                        sends++; pushes++; records++;
                        check(com.daudio.app.dipo.e.b.last == dark, "sender receives the pinned mode");
                        check(DanpungTheme.lastAppearanceMode == (dark ? 1 : 0)
                                && DanpungTheme.lastAppearanceSetting == 1, "native record carries mode and USER(1)");
                    }
                    check(svc.calls == 0 && DanpungProjectionOwner.cpCarNight == -1,
                            "a policy change must not manufacture a stock car callback");
                    check(com.daudio.app.dipo.e.b.calls == sends && DanpungProjectionOwner.appearancePushes == pushes
                            && DanpungTheme.publishAppearanceCalls == records, "dispatch counts for " + policy);
                }
            }
        } finally {
            DanpungProjectionOwner.cpAutoFinalized(svc);
        }
        System.out.println("pinned-appearance-before-car=ok");
    }

    static void testPresavedAppearance(String scenario) throws Exception {
        reset(true);
        AppearanceService svc = new AppearanceService();
        boolean retry = "retry".equals(scenario), knownCar = "override-known".equals(scenario);
        boolean autoKnown = "auto-known".equals(scenario), foreign = "override-foreign".equals(scenario);
        String policy = retry ? "light" : (autoKnown || scenario.startsWith("override") ? "auto" : scenario);
        boolean pinned = !"auto".equals(policy);
        boolean expectSend = pinned || knownCar;
        SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, policy);
        if (scenario.startsWith("override")) SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE_SET, "2");
        if (knownCar || autoKnown) DanpungProjectionOwner.cpAppearanceNight(svc, true);
        Handler.lastAppearancePush = null;
        Handler.appearancePosts = Handler.acceptedAppearancePosts = 0;
        Handler.rejectAppearancePost = retry;
        int sends = com.daudio.app.dipo.e.b.calls, records = DanpungTheme.publishAppearanceCalls;
        DanpungProjectionOwner.AppearanceWatch w;
        synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
            DanpungProjectionOwner.cpAutoActivated(svc, 1);
            w = DanpungProjectionOwner.appearanceWatch;
            if (foreign) {
                DanpungProjectionOwner.cpCarNightService = new java.lang.ref.WeakReference<Object>(new AppearanceService());
                DanpungProjectionOwner.cpCarNight = 1;
            }
        }
        try {
            long deadline = System.nanoTime() + 3000000000L;
            while (true) {
                synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
                    if (!SystemProperties.get(DanpungProjectionOwner.PROP_APPEARANCE_DIAG).isEmpty()) break;
                }
                check(System.nanoTime() < deadline, "watcher published its initial diagnosis");
                Thread.sleep(2);
            }
            synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
                if (foreign) check(SystemProperties.get(DanpungProjectionOwner.PROP_APPEARANCE_DIAG)
                        .startsWith("v1;0;-1;-1;2;"), "diagnostics use only this service's car input");
                if (retry) {
                    check(Handler.appearancePosts >= 1 && Handler.lastAppearancePush == null, "initial post rejected");
                    Handler.rejectAppearancePost = false;
                    check(w.poll(), "unchanged pinned policy retries after rejection");
                }
                Runnable task = Handler.lastAppearancePush;
                if (task != null) task.run();
                System.out.println(scenario + " posts=" + Handler.appearancePosts + " records="
                        + (DanpungTheme.publishAppearanceCalls - records) + " sends="
                        + (com.daudio.app.dipo.e.b.calls - sends) + " service=" + svc.calls);
                check((task != null) == expectSend && Handler.acceptedAppearancePosts == (expectSend ? 1 : 0),
                        "initial post for " + scenario);
                check(DanpungTheme.publishAppearanceCalls - records == (expectSend ? 1 : 0), "record count");
                check(com.daudio.app.dipo.e.b.calls - sends == (pinned ? 1 : 0), "direct sender count");
                check(svc.calls == (knownCar ? 1 : 0) && DanpungProjectionOwner.cpCarNight == (knownCar || autoKnown || foreign ? 1 : -1),
                        "stock callbacks remain service-scoped");
                if (expectSend) {
                    boolean dark = knownCar || "dark".equals(policy);
                    if (pinned) check(com.daudio.app.dipo.e.b.last == dark, "sender mode");
                    check(DanpungTheme.lastAppearanceMode == (dark ? 1 : 0)
                            && DanpungTheme.lastAppearanceSetting == (pinned ? 1 : 2), "record mode and setting");
                }
                int posts = Handler.appearancePosts;
                check(!w.poll() && Handler.appearancePosts == posts, "unchanged input does not duplicate a push");
            }
        } finally {
            Handler.rejectAppearancePost = false;
            DanpungProjectionOwner.cpAutoFinalized(svc);
            w.join(3000);
        }
    }

    static void testAppearancePushUsesLatestCar() throws Exception {
        reset(true);
        AppearanceService svc = new AppearanceService();
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        DanpungProjectionOwner.cpAppearanceNight(svc, false);
        SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "light");
        DanpungProjectionOwner.AppearanceWatch w = DanpungProjectionOwner.appearanceWatch;
        check(w.poll(), "queue a policy push while the car is in day mode");
        Runnable queued = Handler.lastAppearancePush;
        DanpungProjectionOwner.cpAppearanceNight(svc, true);
        queued.run();
        check(svc.calls == 1 && DanpungProjectionOwner.cpCarNight == 1,
              "queued push must preserve the newer OEM night input");
        DanpungProjectionOwner.cpAutoFinalized(svc);
    }

    static void testAppearanceReplacementSurvivesDelayedClear() throws Exception {
        reset(true);
        AppearanceService old = new AppearanceService(), next = new AppearanceService();
        DanpungProjectionOwner.cpAutoActivated(old, 1);
        DanpungProjectionOwner.AppearanceWatch first = DanpungProjectionOwner.appearanceWatch;
        DanpungProjectionOwner.cpAutoActivated(next, 1);
        DanpungProjectionOwner.cpAppearanceNight(next, true);
        DanpungProjectionOwner.AppearanceWatch replacement = DanpungProjectionOwner.appearanceWatch;
        DanpungProjectionOwner.clearInitialNightMode();
        DanpungProjectionOwner.cpPrepareInitialNightMode(next);
        DanpungProjectionOwner.cpAutoFinalized(old);
        first.join(3000);
        check(!first.isAlive() && DanpungProjectionOwner.appearanceWatch == replacement
              && replacement.service.get() == next && DanpungProjectionOwner.cpCarNight == 1,
              "old finalize and generic clear must leave the replacement and its OEM input intact");
        check(DanpungProjectionOwner.consumeInitialNightMode(next), "old finalize preserves the replacement latch");
        SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "dark");
        int records = DanpungTheme.publishAppearanceCalls;
        check(!first.poll() && DanpungTheme.publishAppearanceCalls == records,
              "obsolete watcher cannot publish a policy record or post a push");
        DanpungProjectionOwner.cpAutoFinalized(next);
        replacement.join(3000);
        check(!DanpungProjectionOwner.appearanceWatching() && !replacement.isAlive(), "matching finalize stops watcher");
    }

    static void testAppearanceActivationTicket() throws Exception {
        for(int scenario=0;scenario<6;scenario++) {
            reset(false);
            final class GatedOps extends FakeAutoOps {
                final CountDownLatch entered=new CountDownLatch(1), resume=new CountDownLatch(1);
                Thread worker;
                public boolean isTearingDown() {
                    if(Thread.currentThread()==worker) {
                        entered.countDown();
                        try { if(!resume.await(3,TimeUnit.SECONDS))throw new AssertionError("activation timed out"); }
                        catch(InterruptedException e) { throw new AssertionError(e); }
                    }
                    return super.isTearingDown();
                }
            }
            final GatedOps ops=new GatedOps();
            DanpungProjectionOwner.AutoCarPlay.useOps(ops);
            final Object old=new Object(), next=new Object(), later=new Object();
            if(scenario!=1)DanpungProjectionOwner.cpAutoActivated(old,1);
            ops.worker=new Thread() { public void run(){ DanpungProjectionOwner.cpAutoActivated(next,1); } };
            ops.worker.start();check(ops.entered.await(3,TimeUnit.SECONDS),"new activation started");
            if(scenario<=1)DanpungProjectionOwner.cpAutoFinalized(old);
            else if(scenario==2)DanpungProjectionOwner.cpAutoFinalized(next);
            else if(scenario==3)owner().stop();
            else if(scenario==4) {
                DanpungProjectionOwner.AppearanceWatch w=DanpungProjectionOwner.appearanceWatch;
                w.interrupt();w.join(3000);check(!w.isAlive(),"old watcher exited");
            } else DanpungProjectionOwner.cpAutoActivated(later,1);
            ops.resume.countDown();ops.worker.join(3000);
            check(!ops.worker.isAlive(),"activation resumed");
            DanpungProjectionOwner.AppearanceWatch w=DanpungProjectionOwner.appearanceWatch;
            if(scenario==3)check(w==null,"full owner stop revokes pending activation");
            else {
                Object expected=scenario==2?old:scenario==5?later:next;
                check(w!=null&&w.service.get()==expected&&DanpungProjectionOwner.AutoCarPlay.liveService==expected,
                      "service-specific activation and cancellation, scenario "+scenario);
                DanpungProjectionOwner.cpAutoFinalized(expected);
            }
        }
    }

    // ==================== 0.9.7-r5: a phone paired just now may take over a live wireless AA ====================
    static void bond(String addr, int state, int previous) {
        Intent i = new Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        i.putExtra(BluetoothDevice.EXTRA_DEVICE, (Object) new BluetoothDevice(addr));
        i.putExtra(BluetoothDevice.EXTRA_BOND_STATE, state);
        i.putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, previous);
        owner().bonds.onReceive(null, i);
    }
    static int freshLines() {
        int n = 0;
        synchronized (android.util.Log.lines) {
            for (String l : android.util.Log.lines) if (DanpungProjectionOwner.FRESH_BOND_AA_LINE.equals(l)) n++;
        }
        return n;
    }
    static void testServiceLocalThemeProfile() {
        reset(true);
        SystemProperties.set("sys.danpung.cpmap.diag","m2");
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.started(cp,1);
        long first=owner().generation;
        check(owner().snapshotThemeNegEndLocked().profile==3,"first owner uses M2");
        reset(true);
        SystemProperties.set("sys.danpung.cpmap.diag","r");
        DanpungProjectionOwner.created(cp);
        check(owner().generation==first,"test must reuse a session generation");
        check(owner().snapshotThemeNegEndLocked().profile==1,"new owner must not inherit an old profile");
    }
    static void testConcurrentStopReplacement() throws Exception {
        String failures="";
        for (int mode=0;mode<2;mode++) {
            reset(true);
            SystemProperties.set("persist.danpung.log","1");
            final DanpungProjectionOwner o=owner();
            final boolean deadline=mode==1;
            final long gen=o.generation;
            final DanpungProjectionOwner.Peer peer=new DanpungProjectionOwner.Peer(A,IDA,"","",0,gen);
            o.stopPeer=peer;o.stopGen=gen;o.stopWhy=1;o.requestStopLocked();
            Thread old=new Thread(new Runnable() { public void run() {
                if(deadline)o.stopDeadline(gen,peer,o.stopReceipt);else o.stopDropped();
            }});
            int[] replacement;
            synchronized(android.util.Log.lines) {
                old.start();
                boolean reached=false;
                long limit=System.nanoTime()+5_000_000_000L;
                while(old.isAlive()&&System.nanoTime()<limit&&!reached) {
                    if(old.getState()==Thread.State.BLOCKED)for(StackTraceElement frame:old.getStackTrace())
                        if("android.util.Log".equals(frame.getClassName()))reached=true;
                    if(!reached)Thread.yield();
                }
                check(reached,"old stop entered the log sink outside the owner lock");
                synchronized(o){
                    o.stopClearLocked();
                    replacement=o.stopReceipt;
                    o.stopPeer=peer;o.stopGen=gen;o.stopWhy=1;o.requestStopLocked();
                }
            }
            old.join(5000);
            if(old.isAlive()||o.stopReceipt!=replacement||o.stopPeer!=peer||!o.has(DanpungProjectionOwner.STOPPING))
                failures+=" "+mode;
        }
        check(failures.isEmpty(),"old log completion erased replacement stop"+failures);
    }
    static void testSupersededAttach() {
        reset(true);
        Bridge.sAddr=A;
        Bridge.sSession=true;
        Object ticket=DanpungProjectionOwner.queueToken();
        check(DanpungProjectionOwner.allowQueued(A,ticket,4),"initial SPP attach admitted");
        DanpungTheme.duringOffer=new Runnable(){public void run(){
            owner().queueToken=new int[0];
            Bridge.sAddr=B;
            Bridge.sSession=true;
        }};
        check(DanpungProjectionOwner.holdAttach(new Runnable(){public void run(){
            throw new AssertionError("superseded SPP attach was reposted");
        }},A,ticket),"drop selection superseded during theme query");
        check(B.equals(Bridge.sAddr)&&Bridge.sSession,"new SPP selection is untouched");
    }
    static void testFreshBondAaTakeover() {
        // (1) No AA: the iPhone paired now attaches and publishes status 3 as before.
        reset(true);
        SystemProperties.set("persist.danpung.log", "1");
        android.util.Log.lines.clear();
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(owner().freshBondAddr != null && DanpungProjectionOwner.allowAuto(A), "fresh1 allowAuto");
        publishSession(A, IDA);
        check(countEvent("A/0=3") == 1 && cp.disconnects == 0 && owner().freshBondAddr == null && freshLines() == 0,
                "fresh1 status 3, bond consumed at connected post, no AA line: " + pp.events);
        System.out.println("PASS fresh1_no_aa_new_iphone");

        // (2) Live wireless AA: the iPhone paired now passes all four layers, takes the screen, and posts status 3
        // (PhoneProjection then ends the AA through its own disconnectPP).
        reset(true);
        SystemProperties.set("persist.danpung.log", "1");
        android.util.Log.lines.clear();
        DanpungProjectionOwner.aaStatusOverride = 6;
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(DanpungProjectionOwner.allowAuto(A), "fresh2 allowAuto during AA");
        check(DanpungProjectionOwner.allowQueued(A, null, 4), "fresh2 allowQueued during AA");
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(A);
        DanpungProjectionOwner.details(cp, IDA, "02:00:00:00:00:01", "Phone", null);
        DanpungProjectionOwner.started(cp, 1);
        check(DanpungProjectionOwner.AutoCarPlay.userSelected(), "fresh2 screen/autoplay gates see a user selection");
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(owner().active != null && A.equals(owner().active.address) && cp.disconnects == 0,
                "fresh2 attributed, never aborted: disconnects=" + cp.disconnects);
        check(countEvent("A/0=3") == 1, "fresh2 status 3 posted: " + pp.events);
        check(freshLines() >= 3, "fresh2 diagnostic line per layer: " + freshLines());
        check(owner().freshBondAddr == null, "fresh2 one-shot bond consumed at connected post");
        // Native order is not guaranteed: started() before details() takes the same path.
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        DanpungProjectionOwner.created(cp);
        DanpungProjectionOwner.handshake(A);
        DanpungProjectionOwner.started(cp, 1);
        DanpungProjectionOwner.details(cp, IDA, "02:00:00:00:00:01", "Phone", null);
        dipo.active = true;
        DanpungProjectionOwner.status(cp, 1);
        drain();
        check(owner().active != null && A.equals(owner().active.address) && cp.disconnects == 0
                && countEvent("A/0=3") == 1, "fresh2 started-before-details: " + cp.disconnects + " " + pp.events);
        System.out.println("PASS fresh2_aa_new_iphone_takes_over");

        // (3) Live AA, an iPhone bonded before (no BONDING -> BONDED now): blocked exactly as before.
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        android.util.Log.lines.clear();
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE);
        check(owner().freshBondAddr == null && !DanpungProjectionOwner.allowAuto(A)
                && !DanpungProjectionOwner.allowQueued(A, null, 4), "fresh3 background reconnect blocked");
        publishSession(A, IDA);
        check(cp.disconnects == 1 && countEvent("A/0=3") == 0 && freshLines() == 0,
                "fresh3 unsolicited session aborted: " + cp.disconnects + " " + pp.events);
        // The same phone paired 91 s ago is no longer fresh.
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        advance(91000L);
        check(!DanpungProjectionOwner.allowAuto(A) && owner().freshBondAddr == null, "fresh3 expired after 90 s");
        // Unpairing it again, or stopping the owner, revokes the approval.
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        bond(A, BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDED);
        check(owner().freshBondAddr == null, "fresh3 BOND_NONE clears");
        System.out.println("PASS fresh3_aa_existing_iphone_blocked");

        // (4) Live AA, a non-CarPlay device (earbuds, Android phone) paired now: no other phone gains approval and
        // the owner never touches the AA.
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        bond(C, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(owner().freshBondAddr != null && !DanpungProjectionOwner.allowAuto(A)
                && !DanpungProjectionOwner.allowQueued(A, null, 4), "fresh4 other phone still blocked");
        check(cp.disconnects == 0 && pp.events.isEmpty(), "fresh4 no CarPlay action: " + pp.events);
        DanpungProjectionOwner.actions.connectPP(1, B, IDB, 1);
        drain();
        check(owner().freshBondAddr == null, "fresh4 another phone's explicit tap clears the bond");
        System.out.println("PASS fresh4_aa_non_cp_bond_keeps_aa");

        // (5) R2 P1-1A: the BTCM connect's scheduleSppConnect reaches allowAuto before BOND_BONDED arms the bond.
        // The refused SPP bootstrap re-enters once from the bond receiver, and the re-entry is then admitted.
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        check(!DanpungProjectionOwner.allowAuto(A) && A.equals(owner().lastBlockedPeer), "fresh5 early BTCM skipped");
        int sched = Bridge.scheduled.size();
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(Bridge.scheduled.size() == sched + 1 && A.equals(Bridge.scheduled.get(sched)),
                "fresh5 one SPP re-bootstrap: " + Bridge.scheduled);
        check(DanpungProjectionOwner.allowAuto(A), "fresh5 re-entry admitted by the fresh bond");
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(Bridge.scheduled.size() == sched + 1, "fresh5 a repeated broadcast does not schedule again");
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        check(!DanpungProjectionOwner.allowAuto(A), "early refusal in profile 0");
        sched = Bridge.scheduled.size();
        UserProfileManager.type=1;
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(Bridge.scheduled.size()==sched, "another profile cannot spend an earlier refusal");
        // Normal order (bond first, BTCM later): nothing extra is scheduled by the receiver.
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        sched = Bridge.scheduled.size();
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(Bridge.scheduled.size() == sched && DanpungProjectionOwner.allowAuto(A), "fresh5 normal order untouched");
        // Deleted, then paired again in the same boot (no AA): the BTCM connect before the broadcast is refused
        // silently as deleted. Its bond re-enters the bootstrap once.
        reset(true);
        bond(A, BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDED);
        check(!DanpungProjectionOwner.allowAuto(A), "fresh5 deleted phone refused");
        sched = Bridge.scheduled.size();
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(Bridge.scheduled.size() == sched + 1 && DanpungProjectionOwner.allowAuto(A),
                "fresh5 deleted then re-paired re-bootstraps once: " + Bridge.scheduled);
        // A refusal older than the window (a phone blocked earlier, unpaired and paired again later) does not.
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        check(!DanpungProjectionOwner.allowAuto(A), "fresh5 stale refusal");
        advance(10001L);
        sched = Bridge.scheduled.size();
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(Bridge.scheduled.size() == sched, "fresh5 stale refusal does not re-bootstrap: " + Bridge.scheduled);
        // A background reconnect (no BONDING) of a blocked phone, or another device paired now, never re-bootstraps.
        reset(true);
        DanpungProjectionOwner.aaStatusOverride = 6;
        check(!DanpungProjectionOwner.allowAuto(A), "fresh5 existing phone blocked");
        sched = Bridge.scheduled.size();
        bond(A, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE);
        bond(C, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING);
        check(Bridge.scheduled.size() == sched && A.equals(owner().lastBlockedPeer),
                "fresh5 existing or other device: no SPP bootstrap: " + Bridge.scheduled);
        System.out.println("PASS fresh5_early_btcm_rebootstraps_once");
    }

    // 0.9.7-r5: auto in a climate session (S1/S2) republishes Automatic + the car's mode on each real onDimChanged.
    static void testAutoAppearanceFollowsCarNight() throws Exception {
        reset(true);
        java.lang.reflect.Method mode = kr.danpung.cpc.CpAppearance.class.getDeclaredMethod("sessionMode", Integer.TYPE);
        mode.setAccessible(true);
        AppearanceService svc = new AppearanceService();
        SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "auto");
        mode.invoke(null, Integer.valueOf(2));
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        try {
            synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
                DanpungProjectionOwner.AppearanceWatch w = DanpungProjectionOwner.appearanceWatch;
                check(w != null, "watch started");
                if (w.pushQueued) Handler.lastAppearancePush.run();
                check(!w.pushQueued, "no pending push");
                DanpungProjectionOwner.cpAppearanceNight(svc, false);
                check(!w.pushQueued, "the first car value is not a change");
                int records = DanpungTheme.publishAppearanceCalls;
                check(DanpungProjectionOwner.cpAppearanceNight(svc, true), "auto keeps the car's night");
                check(w.pushQueued, "day -> night queues one push");
                Handler.lastAppearancePush.run();
                check(DanpungTheme.publishAppearanceCalls == records + 1 && DanpungTheme.lastAppearanceMode == 1
                        && DanpungTheme.lastAppearanceSetting == 1, "record night=1 setting=1 (USER)");
                check(!w.pushQueued, "the push's own setNightMode re-entry does not loop");
                DanpungProjectionOwner.cpAppearanceNight(svc, true);
                check(!w.pushQueued, "an unchanged value queues nothing");
                check(!DanpungProjectionOwner.cpAppearanceNight(svc, false) && w.pushQueued, "night -> day queues");
                Handler.lastAppearancePush.run();
                check(DanpungTheme.lastAppearanceMode == 0 && DanpungTheme.lastAppearanceSetting == 1, "record day");
                // Stock S0: auto stays USER and a car change never queues an appearance push.
                mode.invoke(null, Integer.valueOf(0));
                DanpungProjectionOwner.cpAppearanceNight(svc, true);
                check(!w.pushQueued, "S0 auto is untouched");
                java.lang.reflect.Method signal = kr.danpung.cpc.CpAppearance.class.getDeclaredMethod(
                        "sessionMode", Integer.TYPE, Integer.TYPE);
                signal.setAccessible(true);
                signal.invoke(null, 0, 5);
                check(DanpungProjectionOwner.appearanceManagesAuto(), "signal-only S0 tracks automatic changes");
                check(!DanpungProjectionOwner.cpAppearanceNight(svc, false) && w.pushQueued,
                        "signal-only S0 receives the day edge");
                Handler.lastAppearancePush.run();
                check(!w.pushQueued && DanpungTheme.lastAppearanceMode == 0, "signal-only day push is non-recursive");
                DanpungProjectionOwner.ThemeNegProf latch = new DanpungProjectionOwner.ThemeNegProf();
                check(latch.start(71L, 5) == 5 && latch.of(71L, 1) == 5 && latch.of(72L, 1) == 1,
                        "profile 5 survives a bench change until the session ends");
            }
        } finally {
            mode.invoke(null, Integer.valueOf(0));
            DanpungProjectionOwner.cpAutoFinalized(svc);
        }
        System.out.println("auto-appearance-follows-car=ok");
    }

    // Drive the existing reflection boundary without adding a second OEM reader to the owner.
    static int videoResult;
    static AppearanceService duringResolve;
    static boolean stopDuringResolve;
    public static int resolveVideoSample(int raw) {
        int value=videoResult;
        if (stopDuringResolve) {
            stopDuringResolve = false;
            SystemProperties.set("sys.danpung.accstop", "1");
        }
        if (duringResolve != null) {
            AppearanceService active = duringResolve;
            duringResolve = null;
            DanpungProjectionOwner.cpAppearanceNight(active, false);
        }
        return value;
    }

    static void testVideoSetupWatch() throws Exception {
        reset(true);
        java.lang.reflect.Method session = kr.danpung.cpc.CpAppearance.class.getDeclaredMethod(
                "sessionMode", Integer.TYPE, Integer.TYPE);
        session.setAccessible(true);
        java.lang.reflect.Field projection=kr.danpung.cpc.CpAppearance.class.getDeclaredField("projectionNight");
        projection.setAccessible(true);
        Object previous=projection.get(null);
        try {
            projection.set(null,OwnerRegressionSuite.class.getMethod("resolveVideoSample",Integer.TYPE));
            SystemProperties.set("persist.danpung.log", "0");
            SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "auto");
            SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE_SET, "");
            for (int mode = 0; mode <= 2; mode++) for (int raw = 0; raw >= -1; raw--) {
                session.invoke(null, mode, 6);
                AppearanceService svc = new AppearanceService();
                DanpungProjectionOwner.AppearanceWatch w = new DanpungProjectionOwner.AppearanceWatch(svc, "auto", "");
                synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
                    DanpungProjectionOwner.appearanceWatch = w;
                    DanpungProjectionOwner.cpCarNightService = new java.lang.ref.WeakReference<Object>(svc);
                    DanpungProjectionOwner.cpCarNight = raw;
                    DanpungProjectionOwner.cpCarNightSeq++;
                    w.cursor[1] = raw; // previously committed effective reading
                }
                videoResult = raw;
                check(!w.poll(), "unchanged or missing VideoSetup reading stays quiet");
                int start = DanpungProjectionOwner.appearancePushes;
                int[] sequence = raw == 0 ? new int[]{1, 0} : new int[]{0, 1, 0};
                for (int expected : sequence) {
                    videoResult = expected;
                    check(w.poll() && w.pushQueued, "VideoSetup edge queues with raw=" + raw + " mode=" + mode);
                    Handler.lastAppearancePush.run();
                    boolean sent = raw < 0 ? com.daudio.app.dipo.e.b.last : svc.lastMapped;
                    check(sent == (expected == 1) && DanpungTheme.lastAppearanceMode == expected
                            && DanpungProjectionOwner.cpCarNight == raw, "effective mode delivered, genuine input retained");
                    check(!w.poll() && !w.pushQueued, "no duplicate for the same VideoSetup reading");
                }
                check(DanpungProjectionOwner.appearancePushes == start + sequence.length, "one send per edge");
                videoResult = 1;
                if (raw == 0) {
                    duringResolve = svc;
                    check(!w.poll() && !w.pushQueued, "a concurrent callback supersedes the poll snapshot");
                }
                SystemProperties.set("sys.danpung.accstop", "1");
                check(!w.poll(), "no automatic push after ACC stops");
                SystemProperties.set("sys.danpung.accstop", "");
                Handler.rejectAppearancePost = true;
                check(!w.poll() && !w.pushQueued, "rejected post does not consume the edge");
                Handler.rejectAppearancePost = false;
                check(w.poll(), "retry the same edge");
                videoResult = 0;
                Handler.lastAppearancePush.run();
                check(DanpungTheme.lastAppearanceMode == 0 && !w.poll(), "delivery observes current value only once");
                videoResult = 1;
                check(w.poll(), "queue edge just before ACC off");
                int beforeOff = DanpungProjectionOwner.appearancePushes;
                SystemProperties.set("sys.danpung.accstop", "1");
                Handler.lastAppearancePush.run();
                check(DanpungProjectionOwner.appearancePushes == beforeOff
                        && DanpungTheme.lastAppearanceMode == 0 && !w.pushQueued,
                        "a pending update must not publish or send across ACC off");
                SystemProperties.set("sys.danpung.accstop", "");
                check(w.poll(), "resume must re-read an uncommitted day/night edge");
                Handler.lastAppearancePush.run();
                check(DanpungProjectionOwner.appearancePushes == beforeOff + 1
                        && DanpungTheme.lastAppearanceMode == 1, "resume sends once");
                videoResult = 0;
                check(w.poll(), "queue before the dim reader changes power");
                stopDuringResolve = true;
                Handler.lastAppearancePush.run();
                check(!stopDuringResolve && DanpungProjectionOwner.appearancePushes == beforeOff + 1
                        && DanpungTheme.lastAppearanceMode == 1, "ACC off during resolve wins before record write");
                SystemProperties.set("sys.danpung.accstop", "");
                check(w.poll(), "queue last edge");
                Runnable stale = Handler.lastAppearancePush;
                DanpungProjectionOwner.stopAppearanceWatch(svc);
                int pushes = DanpungProjectionOwner.appearancePushes;
                stale.run();
                check(!w.poll() && DanpungProjectionOwner.appearancePushes == pushes, "retired watch cannot publish");
            }
        } finally {
            DanpungProjectionOwner.stopAppearanceWatch(null);
            projection.set(null,previous);
            duringResolve = null;
            Handler.rejectAppearancePost = false;
            session.invoke(null, 0, 0);
        }
        System.out.println("video-setup-watch=ok");
    }

    static void testTimedNightSignal() throws Exception {
        reset(true);
        java.lang.reflect.Method session = kr.danpung.cpc.CpAppearance.class.getDeclaredMethod(
                "sessionMode", Integer.TYPE, Integer.TYPE);
        session.setAccessible(true);
        String key = "sys.danpung.lighttest";
        SystemProperties.set("ro.build.product", "NEEV.KOR.0000.V040.001.261103");
        check(DanpungProjectionOwner.mapDiagProfile() == 6, "owner selects center on NEEV V040");
        SystemProperties.set(DanpungProjectionOwner.PROP_MAP_DIAG, "m2");
        check(DanpungProjectionOwner.mapDiagProfile() == 3, "owner keeps explicit bench profile");
        SystemProperties.set(DanpungProjectionOwner.PROP_MAP_DIAG, "");
        for (int profile : new int[]{5, 6})
        for (int mode = 0; mode <= 2; mode++) for (int raw = -1; raw <= 1; raw++) {
            for (String choice : new String[]{"auto", "light", "dark"}) {
                AppearanceService svc = new AppearanceService();
                SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, choice);
                session.invoke(null, mode, profile);
                DanpungProjectionOwner.AppearanceWatch w = new DanpungProjectionOwner.AppearanceWatch(svc, choice, "");
                synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
                    DanpungProjectionOwner.appearanceWatch = w;
                    DanpungProjectionOwner.cpCarNightService = new java.lang.ref.WeakReference<Object>(svc);
                    DanpungProjectionOwner.cpCarNight = raw;
                }
                int before = com.daudio.app.dipo.e.b.calls;
                android.os.SystemClock.T = 90000L;
                SystemProperties.set(key, "90000");
                for (int i = 0; i < 3; i++) {
                    android.os.SystemClock.T = 90000L + 10000L * i;
                    int edges = kr.danpung.cpc.CarPlayPolicy.edges;
                    check(w.poll() && w.pushQueued, "timer posts day/night edge " + mode + "/" + raw + "/" + choice);
                    check(kr.danpung.cpc.CarPlayPolicy.edges == edges + 1,
                            "refresh DCP2 before posting the stock night command");
                    Handler.lastAppearancePush.run();
                    boolean mapped = raw < 0 ? com.daudio.app.dipo.e.b.last : svc.lastMapped;
                    check(mapped == (i == 1) && !w.pushQueued && DanpungProjectionOwner.cpCarNight == raw,
                            "test signal leaves the last real sample untouched");
                    int[] resolved = DanpungProjectionOwner.appearance(raw, choice, "");
                    check(resolved[2] == 1 &&
                            resolved[0] == (profile == 6 ? i % 2 + 1 : 0), "center policy and OEM echo aligned");
                    check((raw < 0 ? com.daudio.app.dipo.e.b.calls - before : svc.calls) == i + 1,
                            "one OEM send per phase");
                    android.os.SystemClock.T += 9999L;
                    check(!w.poll(), "no duplicate before phase boundary");
                }
                SystemProperties.set(key, "");
                check(w.poll(), "leaving test returns to the saved choice");
                Handler.lastAppearancePush.run();
                if (raw >= 0 || !"auto".equals(choice)) {
                    boolean restored = raw < 0 ? com.daudio.app.dipo.e.b.last : svc.lastMapped;
                    check(restored == ("dark".equals(choice) || ("auto".equals(choice) && raw == 1)),
                            "saved policy restored");
                } else {
                    check(com.daudio.app.dipo.e.b.calls - before == 3, "no invented night when raw is unknown");
                }
                SystemProperties.set(key, "119999");
                check(w.poll(), "next test scheduled");
                Runnable stale = Handler.lastAppearancePush;
                DanpungProjectionOwner.stopAppearanceWatch(svc);
                int pushes = DanpungProjectionOwner.appearancePushes;
                stale.run();
                check(!w.poll() && DanpungProjectionOwner.appearancePushes == pushes, "retired watcher cannot send");
                SystemProperties.set(key, "");
            }
        }
        System.out.println("timed-night-signal=ok");
    }

    static void testVehicleDimFallbackAndTelemetry() throws Exception {
        reset(true);
        java.lang.reflect.Method mode = kr.danpung.cpc.CpAppearance.class.getDeclaredMethod("sessionMode", Integer.TYPE);
        mode.setAccessible(true);
        AppearanceService svc = new AppearanceService();
        java.io.File tmpDir = java.nio.file.Files.createTempDirectory("dp-theme-neg-").toFile();
        try {
            // 1. IVideoSetupService fallback resolves initial rawCarNight before onDimChanged and emits cpdim v=1.
            android.util.Log.lines.clear();
            SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "auto");
            SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE_SET, "");
            mode.invoke(null, Integer.valueOf(2));
            DanpungProjectionOwner.testVehicleDimProbe = new DanpungProjectionOwner.VehicleDimProbe() {
                public int[] read() { return new int[]{1, 0, 0}; }
            };
            DanpungProjectionOwner.cpPrepareInitialNightMode(svc);
            check(DanpungProjectionOwner.cpCarNight == 1, "fallback seeds initial rawCarNight=1 before onDimChanged");
            boolean sawDim4 = false;
            synchronized (android.util.Log.lines) {
                for (String l : android.util.Log.lines) {
                    if (l.startsWith("cpdim v=1 seq=") && l.contains(" src=4 dim=0 illum=0 raw=1 pol=0 set=1 eff=1 skip=0")) {
                        sawDim4 = true;
                    }
                }
            }
            check(sawDim4, "cpdim v=1 src=4 emitted with exact numeric fields");

            // 2. P1-2: concurrent onDimChanged(true) arriving during readVehicleDim() MUST NOT be overwritten by stale day(0).
            final AppearanceService raceSvc = new AppearanceService();
            DanpungProjectionOwner.stopAppearanceWatch(null);
            android.os.SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "auto");
            android.os.SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE_SET, "");
            DanpungProjectionOwner.testVehicleDimProbe = new DanpungProjectionOwner.VehicleDimProbe() {
                public int[] read() {
                    // Simulate Binder callback arriving mid-probe with real night(1) while stale probe returns day(0).
                    DanpungProjectionOwner.cpAppearanceNight(raceSvc, true);
                    return new int[]{0, 1, -1};
                }
            };
            DanpungProjectionOwner.AppearanceWatch raceWatch = new DanpungProjectionOwner.AppearanceWatch(raceSvc, "auto", "");
            synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
                DanpungProjectionOwner.appearanceWatch = raceWatch;
                DanpungProjectionOwner.cpCarNight = -1;
                DanpungProjectionOwner.cpCarNightService = null;
                DanpungProjectionOwner.cpCarNightSeq++;
            }
            DanpungTheme.lastAppearanceMode = -1;
            new DanpungProjectionOwner.AppearancePush(raceWatch).run();
            check(DanpungProjectionOwner.cpCarNight == 1,
                    "P1-2: concurrent onDimChanged(true) survives stale readVehicleDim()=0");
            check(DanpungTheme.lastAppearanceMode == 1,
                    "P1-2: AppearancePush publishes night(1), not stale day(0)");
            check(raceSvc.calls == 1 && raceSvc.lastMapped,
                    "P1-2: setNightMode receives night(true), not stale day(false)");

            // Also verify cpPrepareInitialNightMode ignores stale probe when onDimChanged raced in.
            final AppearanceService prepSvc = new AppearanceService();
            DanpungProjectionOwner.stopAppearanceWatch(null);
            DanpungProjectionOwner.testVehicleDimProbe = new DanpungProjectionOwner.VehicleDimProbe() {
                public int[] read() {
                    DanpungProjectionOwner.cpAppearanceNight(prepSvc, true);
                    return new int[]{0, 1, -1};
                }
            };
            DanpungProjectionOwner.cpPrepareInitialNightMode(prepSvc);
            check(DanpungProjectionOwner.cpCarNight == 1,
                    "P1-2: cpPrepareInitialNightMode keeps newer onDimChanged(true) over stale probe 0");

            DanpungProjectionOwner.stopAppearanceWatch(null);
            DanpungProjectionOwner.testVehicleDimProbe = new DanpungProjectionOwner.VehicleDimProbe() {
                public int[] read() {
                    DanpungProjectionOwner.stopAppearanceWatch(prepSvc);
                    return new int[]{0, 1, -1};
                }
            };
            DanpungProjectionOwner.cpPrepareInitialNightMode(prepSvc);
            check(DanpungProjectionOwner.cpCarNight == -1 && DanpungProjectionOwner.cpCarNightService == null,
                    "a late VideoSetup result cannot revive a stopped service");
            check(!DanpungProjectionOwner.consumeInitialNightMode(prepSvc), "stop also retires initial offer");

            // 3. P1-8: cptheme_neg v=1 validates gate ([1,1,0,stamp,seq>0] & <=20s) and 0x4301 asset reply honestly.
            byte[] validReply = new byte[]{
                0x40, 0x40, 0x00, 47, 0x43, 0x01,
                0x00, 0x08, 0x00, 0x01, 0x00, 0x04, 0x00, 0x01,
                0x00, 0x04, 0x00, 0x02,
                0x00, 0x04, 0x00, 0x03,
                0x00, 0x04, 0x00, 0x04,
                0x00, 0x04, 0x00, 0x05,
                0x00, 0x09, 0x00, 0x06, '1', '9', '.', '0', 0x00,
                0x00, 0x08, 0x00, 0x07, 0x00, 0x04, 0x00, 0x01
            };
            android.os.SystemClock.T = 50000L; // monotonic seconds = 50
            DanpungProjectionOwner.testThemeFilesDir = tmpDir;
            java.nio.file.Files.write(new java.io.File(tmpDir, "danpung-theme.ready").toPath(), "123\\n".getBytes("US-ASCII"));
            java.nio.file.Files.write(new java.io.File(tmpDir, "danpung-theme.req").toPath(), "1 4 3 1\\n".getBytes("US-ASCII"));
            java.nio.file.Files.write(new java.io.File(tmpDir, "danpung-cpc.setup").toPath(), "2 15 15 1 1 3 1 1 1 1 1 4 3 1\\n".getBytes("US-ASCII"));

            // 3a. Invalid gate (g[1]=2, g[2]=10) and invalid reply ("x") MUST report gate=0 and asset=0.
            android.util.Log.lines.clear();
            java.nio.file.Files.write(new java.io.File(tmpDir, "danpung-theme.reply").toPath(), "x".getBytes("US-ASCII"));
            java.nio.file.Files.write(new java.io.File(tmpDir, "danpung-theme.gate").toPath(), "1 2 10 20 30\\n".getBytes("US-ASCII"));
            DanpungProjectionOwner.emitThemeNeg(svc, 7L);
            boolean sawInvalid = false;
            synchronized (android.util.Log.lines) {
                for (String l : android.util.Log.lines) {
                    if (l.startsWith("cptheme_neg v=1 seq=")
                            && l.endsWith(" sess=7 gate=0 rx4300=4 req_tags=287 tx4301=3 asset=0 setup_of=15 setup_en=15")) {
                        sawInvalid = true;
                    }
                }
            }
            check(sawInvalid, "P1-8: invalid gate + bogus reply emits gate=0 asset=0: " + android.util.Log.lines);

            // 3b. Valid gate ([1,1,0,40,7], 10s old <= 20s) + valid S2 0x4301 reply + tx4301=3 MUST report gate=1 asset=1.
            android.util.Log.lines.clear();
            java.nio.file.Files.write(new java.io.File(tmpDir, "danpung-theme.reply").toPath(), validReply);
            java.nio.file.Files.write(new java.io.File(tmpDir, "danpung-theme.gate").toPath(), "1 1 0 40 7\\n".getBytes("US-ASCII"));
            DanpungProjectionOwner.emitThemeNeg(svc, 8L);
            boolean sawValid = false;
            synchronized (android.util.Log.lines) {
                for (String l : android.util.Log.lines) {
                    if (l.startsWith("cptheme_neg v=1 seq=")
                            && l.endsWith(" sess=8 gate=1 rx4300=4 req_tags=287 tx4301=3 asset=1 setup_of=15 setup_en=15")) {
                        sawValid = true;
                    }
                }
            }
            check(sawValid, "P1-8: valid gate + valid S2 reply + tx4301>0 emits gate=1 asset=1: " + android.util.Log.lines);

            // 3c. Valid gate + valid reply but tx4301=0 MUST report gate=1 asset=0.
            android.util.Log.lines.clear();
            java.nio.file.Files.write(new java.io.File(tmpDir, "danpung-theme.req").toPath(), "1 4 0 0\\n".getBytes("US-ASCII"));
            DanpungProjectionOwner.emitThemeNeg(svc, 9L);
            boolean sawUnsent = false;
            synchronized (android.util.Log.lines) {
                for (String l : android.util.Log.lines) {
                    if (l.startsWith("cptheme_neg v=1 seq=")
                            && l.endsWith(" sess=9 gate=1 rx4300=4 req_tags=31 tx4301=0 asset=0 setup_of=15 setup_en=15")) {
                        sawUnsent = true;
                    }
                }
            }
            check(sawUnsent, "P1-8: tx4301=0 reports asset=0 even when reply exists: " + android.util.Log.lines);

            // 3d. Expired gate (21s old) and legacy v2 gate MUST report gate=0.
            for (String badGate : new String[]{"1 1 0 29 7\\n", "2 1 0 45 7\\n", "1 1 0 51 7\\n", "1 1 0 45 0\\n",
                    "1 1 0 45 7", "1 1 0 45 7 \\n", "1 1 0 45 12345678\\n"}) {
                android.util.Log.lines.clear();
                java.nio.file.Files.write(new java.io.File(tmpDir, "danpung-theme.gate").toPath(), badGate.getBytes("US-ASCII"));
                DanpungProjectionOwner.emitThemeNeg(svc, 10L);
                boolean sawZero = false;
                synchronized (android.util.Log.lines) {
                    for (String l : android.util.Log.lines) {
                        if (l.startsWith("cptheme_neg v=1 seq=") && l.contains(" sess=10 gate=0 ")) sawZero = true;
                    }
                }
                check(sawZero, "P1-8: rejected gate reports gate=0 for " + badGate + ": " + android.util.Log.lines);
            }
        } finally {
            DanpungProjectionOwner.testVehicleDimProbe = null;
            DanpungProjectionOwner.testThemeFilesDir = null;
            mode.invoke(null, Integer.valueOf(0));
            DanpungProjectionOwner.cpAutoFinalized(svc);
            java.io.File[] children = tmpDir.listFiles();
            if (children != null) for (java.io.File f : children) f.delete();
            tmpDir.delete();
        }
        System.out.println("dim-fallback-and-telemetry=ok");
    }

    static void testCpAppearanceAndV040Layout() throws Exception {
        reset(true);
        // cp_appearance mapping shared with hooks.c (APPEARANCE_AUTOMATIC/USER/ALWAYS = 0/1/2, "2 pid mode setting").
        check(kr.danpung.cpc.CpAppearance.policyOf("dark") == 2 && kr.danpung.cpc.CpAppearance.policyOf("light") == 1
                && kr.danpung.cpc.CpAppearance.policyOf("auto") == 0 && kr.danpung.cpc.CpAppearance.policyOf("") == 0
                && kr.danpung.cpc.CpAppearance.policyOf(null) == 0, "policy texts");
        for (int policy = 0; policy <= 2; policy++) {
            int expectedSetting = 1;
            for (String override : new String[]{null, "", "3", " 0"}) {
                check(kr.danpung.cpc.CpAppearance.settingForPolicy(policy, override) == expectedSetting,
                        "0.9.7-r6 unifies all policies to SETTING_USER (1) unless overridden");
            }
            for (int setting = 0; setting <= 2; setting++) {
                check(kr.danpung.cpc.CpAppearance.settingForPolicy(policy, String.valueOf(setting)) == setting,
                        "explicit bench override");
            }
        }
        check(kr.danpung.cpc.CpAppearance.effectiveNight(-1, 0) == -1 && kr.danpung.cpc.CpAppearance.effectiveNight(1, 0) == 1
                && kr.danpung.cpc.CpAppearance.effectiveNight(1, 1) == 0 && kr.danpung.cpc.CpAppearance.effectiveNight(-1, 2) == 1,
                "light day, dark night, auto the car");
        check("2 42 1 2\\n".equals(kr.danpung.cpc.CpAppearance.formatRow(42, 1, 2)), "native record format");
        check("v1;2;-1;1;2;0".equals(kr.danpung.cpc.CpAppearance.diag(2, -1, 1, 2, 0)), "diag text");

        // The setNightMode hook maps the car's value and records it; any policy text keeps auto.
        SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "dark");
        check(DanpungProjectionOwner.cpAppearanceNight(null, false) && DanpungProjectionOwner.cpCarNight == 0, "dark: day -> night");
        SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "light");
        check(!DanpungProjectionOwner.cpAppearanceNight(null, true) && DanpungProjectionOwner.cpCarNight == 1, "light: night -> day");
        SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "auto");
        check(DanpungProjectionOwner.cpAppearanceNight(null, true) && !DanpungProjectionOwner.cpAppearanceNight(null, false), "auto unchanged");
        SystemProperties.set(DanpungProjectionOwner.PROP_APPEARANCE, "");

        // One watcher per activated service, ended by the finalize that clears the initial night mode.
        DanpungProjectionOwner.AutoCarPlay.useOps(null);
        DipoService svc = new DipoService();
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        check(DanpungProjectionOwner.appearanceWatching(), "activation starts the appearance watcher");
        DanpungProjectionOwner.AppearanceWatch first;
        synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) { first = DanpungProjectionOwner.appearanceWatch; }
        DanpungProjectionOwner.cpAutoActivated(svc, 1);
        synchronized (DanpungProjectionOwner.APPEARANCE_LOCK) {
            check(DanpungProjectionOwner.appearanceWatch == first, "same service keeps its one watcher");
        }
        check(!first.poll(), "unchanged policy posts nothing");
        DanpungProjectionOwner.cpAutoFinalized(svc);
        check(!DanpungProjectionOwner.appearanceWatching(), "finalize stops the watcher");
        first.join(3000L);
        check(!first.isAlive(), "stopped watcher thread exits");

        // The forced re-send: re-armed once, the car's value through the private stock method.
        NightService night = new NightService();
        check(DanpungProjectionOwner.pushNightMode(night, true, false) && night.calls == 1 && night.last && night.forced,
                "push passes the car value past the duplicate check once");
        check(!DanpungProjectionOwner.consumeInitialNightMode(night), "forced send consumed");
        com.daudio.app.dipo.e.b.calls = 0;
        check(DanpungProjectionOwner.pushNightMode(new SenderOnly(), true, false)
                && com.daudio.app.dipo.e.b.calls == 1 && !com.daudio.app.dipo.e.b.last, "fallback sends the mapped value to the one e/b sender");

        // V039/V040 DipoService layout: decided once from every V040 field type, never by name fallback.
        check(DanpungProjectionOwner.dipoLayoutOf(DipoService.class) == DanpungProjectionOwner.DIPO_V039, "host stub is V039");
        check(DanpungProjectionOwner.dipoLayoutOf(FakeDipoV039.class) == DanpungProjectionOwner.DIPO_V039, "V039 shape");
        check(DanpungProjectionOwner.dipoLayoutOf(FakeDipoV040.class) == DanpungProjectionOwner.DIPO_V040, "V040 shape");
        check(DanpungProjectionOwner.dipoLayoutOf(FakeDipoV040Shifted.class) == DanpungProjectionOwner.DIPO_V039,
                "a V040 name with the V039 type is not V040");
        String ds = DanpungProjectionOwner.DIPO_SERVICE;
        check("fJ".equals(DanpungProjectionOwner.dipoV040Row(ds, "fI")[3]) && "fI".equals(DanpungProjectionOwner.dipoV040Row(ds, "fH")[3])
                && "au".equals(DanpungProjectionOwner.dipoV040Row(ds, "at")[3]) && "jq".equals(DanpungProjectionOwner.dipoV040Row(ds, "jo")[3]),
                "shifted DipoService names");
        check(DanpungProjectionOwner.dipoV040Row(ds, "jq") == null && DanpungProjectionOwner.dipoV040Row(ds, "au") == null,
                "no chained rename of a V040 name");
        check("S".equals(DanpungProjectionOwner.dipoV040Row("com.daudio.app.dipo.service.r", "R")[3])
                && DanpungProjectionOwner.dipoV040Row("com.daudio.app.dipo.service.q", "R") == null, "listener q.R -> r.S by class");
        check("as".equals(DanpungProjectionOwner.dipoV040Row("com.daudio.app.dipo.e.b", "ar")[3])
                && DanpungProjectionOwner.dipoV040Row(ds, "mSendCommandHandler") == null, "sender rows and untouched names");
        check(DanpungProjectionOwner.dipoLayout() == DanpungProjectionOwner.DIPO_V039
                && "aM".equals(DanpungProjectionOwner.callDirectionMethod()), "V039 keeps aM");
        DipoService.at.jo = true;
        check(DanpungProjectionOwner.carPlayFinishedFlag() == 1, "V039 read path unchanged");
        DipoService.at.jo = false;

        // cpsessx ce: stock's onSessionFailed reaches the theme by name.
        DanpungProjectionOwner.noteThemeSessionFailed();
        check(DanpungTheme.sessionFailedNotes == 1, "session failure noted for cpsessx ce");
        System.out.println("PASS test34_cpAppearanceAndV040Layout");
    }

    static void testEarlySppAfterBinder() {
        for (final int scenario : new int[]{0,1,2,3,4,5,6,7}) {
            reset(true);
            publishSession(A,IDA);
            DanpungProjectionOwner.finalized(cp,1);
            dipo.active=false;
            DanpungProjectionOwner.status(cp,0);
            drain();
            DanpungProjectionOwner.aaStatusOverride=6;
            Bridge.sBtcm=null;
            DanpungProjectionOwner.actions.connectPP(1,A,IDA,1);
            check(!DanpungProjectionOwner.allowAuto(A),"buffered early SPP");
            cp.onConnect=new Runnable() {
                public void run() {
                    switch (scenario) {
                        case 1: DanpungProjectionOwner.onSppDownDetach(A);break;
                        case 2: DanpungProjectionOwner.testMonoNs+=5000000001L;break;
                        case 3: DanpungProjectionOwner.testMonoNs+=5000000000L;break;
                        case 4: DanpungProjectionOwner.testMonoNs--;break;
                        case 5: DanpungProjectionOwner.onSppDownDetach(B);break;
                        case 6: Bridge.sSession=true;break;
                        case 7: Bridge.sUsb=true;break;
                    }
                }
            };
            drain();
            System.out.println("early="+scenario+" attempts="+cp.connects+" attaches="+Bridge.sppUps.size());
            check(cp.connects==1,"lost explicit selection");
            check(Bridge.sppUps.size()==((scenario==0 || scenario==3 || scenario==5)?1:0),"early SPP was not bound to its live attempt "+scenario);
        }
    }

    static void testComp4Ownership() {
        for (final int which : new int[]{0,1,2,3,4,5,6,7,8,9,10}) {
            reset(true);
            Bridge.sAddr=A;
            Bridge.sBtcm.sppUp.add(A);
            DanpungProjectionOwner.onSppUpAttached();
            Bridge.sBtcm.onProbe=new Runnable() {
                public void run() {
                    switch(which) {
                        case 1: Bridge.sAddr=B;break;
                        case 2: Bridge.sUsb=true;break;
                        case 3: Bridge.sCpWireless=true;break;
                        case 4: Bridge.sCpClient=true;break;
                        case 5: Bridge.sBtcm=null;break;
                        case 6: DanpungProjectionOwner.onSppUpAttached();break;
                        case 7: DanpungProjectionOwner.onSppDownDetach(A);break;
                        case 8: DanpungProjectionOwner.onIap2Connected(5);break;
                        case 9: DanpungProjectionOwner.current=null;break;
                        case 10: DanpungProjectionOwner.onSppDownDetach(B);break;
                    }
                }
            };
            DanpungProjectionOwner.onIap2Connected(4);
            System.out.println("comp4="+which+" session="+Bridge.sSession);
            check(Bridge.sSession==(which==0 || which==10),"late comp4 SPP reply acquired the wrong session, case "+which);
            if (which==6) check(DanpungProjectionOwner.keepSessionOnComp4Disconnect(),"new pending attach was erased");
        }
        for (final long elapsed : new long[]{-1L,0L,4999999999L,5000000000L}) {
            reset(true);Bridge.sAddr=A;
            DanpungProjectionOwner.onSppUpAttached();
            DanpungProjectionOwner.testMonoNs+=elapsed;
            check(DanpungProjectionOwner.keepSessionOnComp4Disconnect()==(elapsed>=0L && elapsed<5000000000L),"comp4 timeout "+elapsed);
        }
        reset(true);Bridge.sAddr=A;DanpungProjectionOwner.onSppUpAttached();Bridge.sAddr=B;
        check(!DanpungProjectionOwner.keepSessionOnComp4Disconnect(),"pending attach migrated to another address");
    }

    static void staleDetachAtRegistration() {
        for (boolean replace : new boolean[]{false,true}) {
            reset(false);
            DanpungProjectionOwner before = owner();
            long issued = before.generation;
            FakeBinder binder = new FakeBinder();
            FakePp service = new FakePp(binder);
            ServiceManager.setService("phoneprojection", binder);
            IPPManager.Stub.map.put(binder, service);
            if (replace) service.onRegister = new Runnable() {
                @Override public void run() {
                    DanpungProjectionOwner.created(cp);
                    DanpungProjectionOwner.handshake(B);
                }
            };
            int previous = countDetachBroadcasts();
            new DanpungProjectionOwner.Work(before, issued, 17, null, 0).run();
            check(service.addListenerCalls == 1 && replace == (before.generation != issued), "registration window");
            int sent = countDetachBroadcasts() - previous;
            check(sent == (replace ? 0 : 1), "old explicit detach reached next session, new=" + replace + " sent=" + sent);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "presaved-appearance".equals(args[0])) {
            testPresavedAppearance(args[1]);
            return;
        }
        if (args.length == 1 && "appearance-before-car".equals(args[0])) {
            testPinnedAppearanceBeforeCarCallback();
            return;
        }
        if (args.length == 1 && "timed-night".equals(args[0])) {
            testVideoSetupWatch();
            testTimedNightSignal();
            return;
        }
        staleDetachAtRegistration();
        testComp4Ownership();
        testEarlySppAfterBinder();
        testIdleKey();
        test01_handoverGenerations();
        test02_binderBindingOwnerAndDelete();
        test05_attemptLifecycleAndEarlySpp();
        testMusicPanelOwnership();
        test06_carplayInitialAutoplayWindow();
        test39_stopRetryFallback();
        test40_deferredConnect();
        test41_independentSlotCancel();
        test42_wiredOwnershipAndLateFinalize();
        test49_profileIsolation();
        testR1_asyncAdmission();
        test50_owedEndDecoupledAndBounded();
        test62_status3Reconciliation();
        testCycle1_c1_04_themeClimateMultiGen();
        testCycle1_c1_05_ambiguousAndRetiringTtl();
        testCycle1_c1_06_ownerConcurrentWaiterAndPpRestart();
        testCycle1_c1_09_connectSilent6Cleanup();
        testCycle1_c1_10_uncertainStatus3Overlap();
        testCycle1_c1_11_endMaxTriesPreserved();
        testCycle1_c1_12_blockedEarlySppAndDeadBootstrap();
        testCycle2_c2_01_sessionFailed();
        testCycle2_c2_02_and_c2_05_deleteAndOwnerBinder();
        testCycle2_c2_03_connectDeadSpp();
        testCycle2_c2_04_unsolicitedProfileIsolation();
        testCycle2_c2_06_promotedDeferredQueueReject();
        testConsensus01_ambiguousDuplicateEndAndFailedLookup();
        testP1_dualIphoneLateStatus5SharedField30();
        testKeepBtDefaultOffAndExplicitOn();
        testPreSessionThemeHooks();
        test28_halfOpenComp4ThemeBootstrapRecovery();
        testNowPlayingWirelessSubscription();
        testRemoteNextHud();
        testRouteSubscriptionRetry();
        testCurrentWirelessRouteStamp();
        testInitialNightModeLifecycle();
        testCpAppearanceAndV040Layout();
        testAppearancePushUsesLatestCar();
        testAppearanceReplacementSurvivesDelayedClear();
        testAppearanceActivationTicket();
        testServiceLocalThemeProfile();
        testConcurrentStopReplacement();
        testSupersededAttach();
        testFreshBondAaTakeover();
        testAutoAppearanceFollowsCarNight();
        testVehicleDimFallbackAndTelemetry();
        System.out.println("ALL 40 REGRESSION SUITES PASSED");
    }
}
"""


CLEAR_RETRY_TEST = """package com.ev6.cpwl;
import android.os.Handler;
import android.os.Message;
import kr.danpung.DanpungCpTurn;
import static com.ev6.cpwl.OwnerRegressionSuite.*;
public class ClearRetryTest {
    public static void main(String[] args) {
        reset(false);
        publishSession(A, IDA);
        Object output = new Object(), binder = new Object();
        RouteSenderStub sender = new RouteSenderStub(output, binder);
        Handler queue = new Handler();
        Message envelope = new Message();
        android.os.SystemClock.T = 60000L;
        envelope.when = 60001L;
        for (int end = 0; end < 3; end++) {
            Object ticket = DanpungProjectionOwner.routeRequest(sender, binder, new String[]{"comp"}, true, false);
            check(!DanpungProjectionOwner.routeReply(ticket, true, false), "accepted ticket");
            check(!DanpungProjectionOwner.scheduleClearRetry(output, 250L), "no queue before route");
            DanpungProjectionOwner.routeInput(queue, output, Integer.valueOf(2), envelope);
            check(!DanpungProjectionOwner.scheduleClearRetry(sender, 250L), "wrong output rejected");
            int before = queue.queue.size();
            queue.rejectDelayed = true;
            check(!DanpungProjectionOwner.scheduleClearRetry(output, 250L), "post failed");
            queue.rejectDelayed = false;
            check(DanpungProjectionOwner.scheduleClearRetry(output, 250L)
                    && DanpungProjectionOwner.scheduleClearRetry(output, 250L)
                    && queue.queue.size() == before + 1, "one queued retry");
            Runnable stale = queue.queue.get(queue.queue.size() - 1).task;
            int calls = DanpungCpTurn.calls;
            if (end == 0) {
                queue.advance(249L);
                check(DanpungCpTurn.calls == calls, "no early retry");
                queue.advance(1L);
                check(DanpungCpTurn.calls == calls + 1, "one retry at deadline");
                calls++;
                check(DanpungProjectionOwner.scheduleClearRetry(output, -1L), "rearm after delivery");
                queue.drainDue();
                check(DanpungCpTurn.calls == ++calls, "negative delay clamped");
            } else if (end == 1) {
                Integer ended = Integer.valueOf(0);
                DanpungProjectionOwner.routeInput(queue, output, ended, envelope);
                check(DanpungProjectionOwner.routeApproved(output, ended)
                        && DanpungProjectionOwner.routeMessageToken(output, ended) == null,
                        "approved phone end still reaches the OEM parser");
            } else {
                publishSession(B, IDB);
            }
            for (Handler.Entry e : queue.queue) check(e.task != stale, "retired callback removed");
            stale.run();
            check(DanpungCpTurn.calls == calls, "dequeued stale retry inert");
            DanpungProjectionOwner.routeStopped(sender);
        }
        System.out.println("clear-retry=ok");
    }
}
"""


LANE_DISPATCH_TEST = """package com.ev6.cpwl;
import java.lang.reflect.Field;
import java.util.Map;
import kr.danpung.DanpungCpLaneSet;
import kr.danpung.DanpungCpStandard;
import kr.danpung.DanpungCpTurn;
import static com.ev6.cpwl.RouteSilence.*;

public final class LaneDispatchTest {
    static final class Hide extends Message {
        int reads;
        Hide() { super(new Item(0, 5, 1), new Item(18, 8, 0)); }
        @Override public Message getItemGroup() { reads++; return this; }
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        RouteState r = strictLaneRightTurn(true);
        for (Item item : new Item[]{new Item(18, 8, 2), new Item(18, 10, "0")}) {
            Message bad = new Message(new Item(0, 5, 1), item);
            input(bad);
            check(DanpungCpTurn.isRejectedRouteDispatch(s.ah, bad) && !DanpungProjectionOwner.routeApproved(s.ah, bad));
        }
        Message end = new Message(new Item(0, 5, 1), new Item(1, 8, 0));
        input(end);
        check(DanpungProjectionOwner.routeApproved(s.ah, end) && DanpungProjectionOwner.routeMessageToken(s.ah, end) == null);
        Message hide = lanePacket(18, 0);
        input(hide);
        check(DanpungCpTurn.isCurrentDispatchLaneOnly() && !DanpungCpTurn.guidanceAllowed());
        DanpungCpStandard.routeBegin(r);
        check(DanpungCpStandard.exactMeters(r) == 80);
        DanpungCpStandard.routeReset(r);
        check(DanpungCpStandard.exactMeters(r) == -1);
        DanpungProjectionOwner.maneuverInput(q, s.ah, new Message(), envelope());
        check(DanpungCpTurn.guidanceAllowed() && DanpungProjectionOwner.routeDispatchMessage(s.ah) == null);

        r = startRightTurn();
        Field field = Output.class.getDeclaredField("Al");
        field.setAccessible(true);
        Map<Integer, Object> routes = (Map<Integer, Object>) field.get(s.ah);
        RouteState sibling = new RouteState();
        sibling.aR = 0;
        routes.put(2, sibling);
        Message unaddressed = new Message(new Item(18, 8, 0));
        check(!DanpungCpTurn.isLaneOnlyRouteSignal(s.ah, unaddressed));
        sibling.aR = 3;
        check(DanpungCpTurn.isLaneOnlyRouteSignal(s.ah, unaddressed));
        Hide inFlight = new Hide();
        input(inFlight);
        check(DanpungProjectionOwner.routeApproved(s.ah, inFlight));
        check(inFlight.reads==1, "classify lane-only envelope once reads="+inFlight.reads);
        Map<?, ?> before = turnRecords("LAST_DIST");
        DanpungProjectionOwner.routeStopped(s);
        check(DanpungCpTurn.isCurrentDispatchLaneOnly() && DanpungCpTurn.isRejectedRouteDispatch(s.ah, inFlight));
        DanpungCpStandard.routeBegin(r);
        int reads = inFlight.reads;
        DanpungCpLaneSet.route(s.ah, inFlight);
        check(inFlight.reads == reads && !DanpungCpTurn.guidanceAllowed() && DanpungCpStandard.exactMeters(r) == 80);
        DanpungCpTurn.routeUpdated(s.ah, inFlight);
        check(before.equals(turnRecords("LAST_DIST")) && DanpungCpTurn.guidanceAllowed());

        r = initDistanceFixture(false);
        check(distUpdate(r, 80, "0.1", 0, false).icon == 67);
        check(distUpdate(r, -1, "90", 2, false).shown == 90);
        check(distUpdate(r, -1, "91", 2, false).icon == 0);
        check(distUpdate(r, -1, "0.1", 0, false).icon == 0);
        check(distUpdate(r, -1, "89", 2, false).shown == 89);
        System.out.println("lane-dispatch-and-display-bound=ok");
    }
}
"""


UNCLASSIFIED_TURN_TEST = """package com.ev6.cpwl;
import kr.danpung.DanpungCpRoute;
import kr.danpung.DanpungCpStandard;
import kr.danpung.DanpungCpTurn;
import static com.ev6.cpwl.RouteSilence.*;

public final class UnclassifiedTurnTest {
    static final Integer COMP = 5;

    // 0x5202 is approved before the OEM parser stores the leg and item 11.
    static void detail(int index, int leg) { detail(index, leg, -120); }
    static void detail(int index, int leg, int degrees) { detail(index, leg, degrees, 0); }
    static ManeuverState detail(int index, int leg, int degrees, int type) {
        Message m = new Message(new Item(0, 5, COMP.intValue()), new Item(1, 5, index),
                new Item(3, 8, type), new Item(5, 6, leg), new Item(6, 10, String.valueOf(leg)),
                new Item(7, 8, 2), new Item(8, 8, 0), new Item(9, 8, 0), new Item(11, 1, degrees));
        DanpungCpRoute.maneuver(m);
        DanpungProjectionOwner.maneuverInput(q, s.ah, m, envelope());
        Object stamp = DanpungProjectionOwner.currentManeuverStamp();
        check(DanpungProjectionOwner.maneuverApproved(s.ah, m)
                && DanpungProjectionOwner.routeTokenValid(s.ah, stamp), "unapproved detail");
        DanpungCpTurn.beforeManeuver(s.ah, m);
        ManeuverState turn = addLeg(s.ah, COMP, index, type, leg);
        DanpungCpStandard.angleReset(turn);
        turn.DU = degrees;
        DanpungCpStandard.rawAngle(turn, turn.DU);
        DanpungCpTurn.afterManeuver(s.ah, m);
        check(DanpungProjectionOwner.currentManeuverStamp() == null, "detail dispatch retained");
        return turn;
    }

    static Message snapshot(int index, int meters) {
        return new Message(new Item(0, 5, COMP.intValue()), new Item(1, 8, 1),
                new Item(10, 6, meters), new Item(13, 5, index));
    }

    static void render(RouteState r, int index, int meters, boolean freshDetail) {
        advance(1000);
        renderNow(r, index, meters, freshDetail);
    }

    static void renderNow(RouteState r, int index, int meters, boolean freshDetail) {
        renderNow(r, index, meters, freshDetail ? 70 : 0, 225);
    }

    static void renderNow(RouteState r, int index, int meters, int expectedIcon, int heading) {
        Message m = snapshot(index, meters);
        input(m);
        Object token = DanpungProjectionOwner.routeMessageToken(s.ah, m);
        check(DanpungProjectionOwner.routeDispatchMessage(s.ah) == m
                && DanpungProjectionOwner.routeApproved(s.ah, m)
                && DanpungProjectionOwner.routeTokenValid(s.ah, token), "unapproved snapshot");
        DanpungCpStandard.routeBegin(r);
        r.bd = new int[]{index};
        r.ba = meters;
        DanpungCpStandard.rawDistance(r, meters);
        int icon = DanpungCpTurn.projection(s.ah, COMP, r, 0);
        if (expectedIcon != 0) {
            check(icon == expectedIcon, "projection at " + meters + "m, got " + icon);
            int distance = DanpungCpStandard.prepareDistance(s.ah, COMP, r);
            int[] f = DanpungCpTurn.format(s.ah, COMP, r, icon);
            check(distance == meters && f != null, "distance or format at " + meters);
            if (meters > 350) check(f[0] == expectedIcon && f[1] == 0 && f[2] == 0 && f[3] == 65535,
                    "far projection");
            else check(f[0] == 13 && f[1] == heading && f[2] > 0 && f[3] == 0, "near angle at " + meters);
            if (meters == 48) check(f[2] == 10, "48m bar");
            c.updateTBTInfo(f[0], f[3], f[1], distance, 0, 0, 0, f[2], 0);
            DanpungCpTurn.sent(s.ah, COMP, r, icon, f);
            DanpungProjectionOwner.routeWritten(s.ah);
        } else {
            check(icon == 0, "unapproved detail supplied an icon");
        }
        DanpungCpTurn.routeUpdated(s.ah, m);
        check(DanpungProjectionOwner.routeDispatchMessage(s.ah) == null, "snapshot retained");
        check(DanpungCpTurn.format(s.ah, COMP, r, expectedIcon == 0 ? 70 : expectedIcon) == null,
                "angle reused outside dispatch");
    }

    // A brief list reversal can carry exactly the last direct distance.
    // Index zero is valid. The previous list alone cannot clear or replace
    // the approved current turn, even when it has a real OEM fallback icon.
    static void transientList(RouteState r, int elapsed, int first, int second) {
        int before = c.mains, clears = c.clears;
        advance(elapsed);
        Message m = snapshot(0, 46);
        input(m);
        check(DanpungProjectionOwner.routeApproved(s.ah, m), "old list envelope");
        DanpungCpStandard.routeBegin(r);
        r.bd = new int[]{0};
        r.ba = 46;
        DanpungCpStandard.rawDistance(r, 46);
        check(DanpungCpTurn.projection(s.ah, COMP, r, 70) == 0, "old list must wait");
        DanpungCpTurn.routeUpdated(s.ah, m);
        check(c.mains == before && c.clears == clears, "old list flashed an icon or clear");
        for (int delay : new int[]{first, second}) {
            advance(delay);
            renderNow(r, 6, 46, true);
            check(c.clears == clears && c.lastIcon == 13, "same approved turn lost after list reversal");
        }
        check(c.mains == before + 2, "both current frames must be eligible");
    }

    public static void main(String[] args) {
        RouteState r = initBoundaryRoute(391);
        detail(0, 46, 0, 1);
        detail(6, 391);
        for (int meters : new int[]{369, 339, 155, 46}) render(r, 6, meters, true);
        transientList(r, 950, 30, 30);
        android.os.Message queued = envelope();
        Object previous = DanpungProjectionOwner.routeToken(s.ah);
        advance(50);
        Object renewed = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
        check(renewed != null && !DanpungProjectionOwner.routeReply(renewed, true, false)
                && !DanpungProjectionOwner.routeTokenValid(s.ah, previous), "renewal");
        advance(50);
        Message old = snapshot(6, 46);
        DanpungProjectionOwner.routeInput(q, s.ah, old, queued);
        check(Boolean.FALSE.equals(DanpungProjectionOwner.routeMessageToken(s.ah, old))
                && !DanpungProjectionOwner.routeApproved(s.ah, old)
                && DanpungCpTurn.projection(s.ah, COMP, r, 0) == 0, "queued snapshot");
        DanpungProjectionOwner.clearRouteMessageToken(s.ah, old);
        render(r, 6, 46, false);
        r = initBoundaryRoute(47);
        detail(3, 47);
        render(r, 3, 35, true);
        render(r, 3, 29, true);

        // An uncertain direction may use the HUD distance column only after
        // our previous main clears, without claiming a new main receipt.
        detail(6, 440, 45);
        byte[] f1 = new byte[81];
        f1[0] = (byte)241;
        f1[1] = 1;
        c.updateLaneInfo(f1);
        DanpungCpTurn.extraSent(c, f1);
        int mains = c.mains, cleared = c.clears, lanesCleared = c.laneClears;
        render(r, 6, 405, false);
        check(c.mains == mains + 1 && c.clears == cleared + 1 && s.ah.hudMeters == 405,
                "clear once then distance only");
        int hudClears = c.distanceClears;
        render(r, 6, 360, false);
        check(c.mains == mains + 1 && c.distanceClears == hudClears && s.ah.hudMeters == 360,
                "same distance slot, no false arrow");
        Object receipt = DanpungCpTurn.routeReceipt(s.ah);
        check(receipt != null && DanpungCpTurn.expireRoute(s.ah, receipt, () -> Boolean.TRUE)
                && c.distanceClears == hudClears + 1 && c.mains == mains + 1, "expire HUD only");
        check(c.laneClears == lanesCleared + 1, "expire only previously acknowledged lanes");

        r = initBoundaryRoute(47);
        detail(3, 47);
        render(r, 3, 35, true);
        detail(6, 440, 45);
        s.ah.rejectDistance = true;
        render(r, 6, 405, false);
        check(DanpungCpTurn.routeReceipt(s.ah) == null, "failed distance has no receipt");

        // The same numeric fields without a stamped 0x5202 cannot authorize a turn.
        r = initBoundaryRoute(47);
        ManeuverState unframed = addLeg(s.ah, COMP, 3, 0, 47);
        unframed.DU = -120;
        DanpungCpStandard.rawAngle(unframed, unframed.DU);
        render(r, 3, 35, false);

        // Cross the AR window with one stamped detail. Only the near heading
        // changes, preserving the original exit angle and the projection icon.
        for (int[] test : new int[][]{{-120, 70, 225}, {-112, 70, 270}, {112, 67, 90}, {120, 67, 135}}) {
            r = initBoundaryRoute(391);
            ManeuverState turn = detail(6, 391, test[0], 0);
            for (int meters : new int[]{369, 339, 48, 48, 42}) {
                advance(1000);
                renderNow(r, 6, meters, test[1], test[2]);
                check(turn.DU == test[0], "original exit angle changed");
            }
        }
        for (int[] spec : new int[][]{{52,174,71},{53,173,66},{13,174,174},{14,173,173}}) {
            r=initBoundaryRoute(391);
            detail(6,391,0,spec[0]);
            advance(1000);
            for (int meters:new int[]{100,33}) {
                Message m=snapshot(6,meters);
                input(m);
                DanpungCpStandard.routeBegin(r);
                r.bd=new int[]{6};
                r.ba=meters;
                DanpungCpStandard.rawDistance(r,meters);
                int icon=DanpungCpTurn.projection(s.ah,COMP,r,0);
                int distance=DanpungCpStandard.prepareDistance(s.ah,COMP,r);
                int[] f=DanpungCpTurn.format(s.ah,COMP,r,icon);
                check(icon==spec[1] && f!=null && distance==meters,"HUD input "+spec[0]+"/"+meters);
                check(f[0]==(spec[0]>=52?25:13),"cluster main kept shape "+spec[0]);
                c.updateTBTInfo(f[0],f[3],f[1],distance,0,0,0,f[2],0);
                DanpungCpTurn.sent(s.ah,COMP,r,icon,f);
                DanpungProjectionOwner.routeWritten(s.ah);
                android.os.SystemProperties.set("sys.danpung.hudfork","1");
                try {
                    check(DanpungCpTurn.hudCurrent(s.ah,icon,COMP,r)==spec[2],"HUD at "+meters);
                    check(f[0]==(spec[0]>=52?25:13),"HUD must not mutate CLU");
                } finally {android.os.SystemProperties.set("sys.danpung.hudfork","");}
                DanpungCpTurn.routeUpdated(s.ah,m);
                advance(1000);
            }
            check(DanpungCpTurn.hudCurrent(s.ah,spec[1],COMP,r)==spec[1],"HUD defaults to original");
            android.os.SystemProperties.set("sys.danpung.hudfork","1");
            try {
                check(DanpungCpTurn.hudCurrent(s.ah,spec[1],COMP,r)==spec[2],"HUD fork "+spec[0]);
                check(DanpungCpTurn.hudCurrent(new Object(),spec[1],COMP,r)==spec[1],"HUD owner mismatch");
                r.bd[0]++;
                check(DanpungCpTurn.hudCurrent(s.ah,spec[1],COMP,r)==spec[1],"HUD step mismatch");
            } finally {android.os.SystemProperties.set("sys.danpung.hudfork","");}
        }
        r = initBoundaryRoute(390);
        ManeuverState ahead = detail(7,300,0,51);
        Message preview = snapshot(6,120);
        input(preview);
        check(DanpungCpTurn.aheadIcon(s.ah,ahead,64)==86, "accepted next ramp");
        check(DanpungCpTurn.aheadIcon(s.ah,ahead,67)==67, "existing glyph kept");
        ManeuverState unapproved = new ManeuverState();
        unapproved.DM=51;
        check(DanpungCpTurn.aheadIcon(s.ah,unapproved,64)==64, "no unstamped preview");
        ahead.DU=90;
        check(DanpungCpTurn.aheadIcon(s.ah,ahead,64)==64, "mutated preview veto");
        ahead.DU=0;
        DanpungProjectionOwner.clearRouteMessageToken(s.ah,preview);
        Object oldOutput = s.ah;
        r=initBoundaryRoute(321);
        check(DanpungCpTurn.aheadIcon(oldOutput,ahead,64)==64 &&
                DanpungCpTurn.aheadIcon(s.ah,ahead,64)==64, "preview belongs to current owner and ticket");

        // Replacing an approved left turn in the OEM table must not apply its
        // item 10 + item 11 proof to a different, unapproved right turn.
        for (int phase : new int[]{0,1,2}) {
            r = initBoundaryRoute(391);
            detail(6,391,-120,0);
            ManeuverState other = new ManeuverState();
            other.DM = 0; other.DK = 6; other.DU = 120;
            DanpungCpStandard.rawAngle(other,120);
            advance(1000);
            Message m = snapshot(6,48);
            input(m);
            DanpungCpStandard.routeBegin(r);
            r.bd = new int[]{6};
            r.ba = 48;
            DanpungCpStandard.rawDistance(r,48);
            if (phase == 0) replaceAfterRead(s.ah,COMP,6,2,other);
            int icon = DanpungCpTurn.projection(s.ah,COMP,r,0);
            check(icon == (phase == 0 ? 0 : 70), "replaced turn received old icon approval " + icon);
            if (phase != 0) {
                check(DanpungCpStandard.prepareDistance(s.ah,COMP,r)==48, "before replacement");
                if (phase == 2) {
                    // Same index but a named, opposite turn after icon selection.
                    addLeg(s.ah, COMP, 6, 2, 391);
                } else replaceAfterRead(s.ah,COMP,6,1,other);
                int[] shown = DanpungCpTurn.format(s.ah,COMP,r,icon);
                check(shown == null, "replaced turn received old heading approval "
                        + java.util.Arrays.toString(shown));
            }
            DanpungCpTurn.routeUpdated(s.ah,m);
        }
        System.out.println("unclassified-turn-dispatch=ok");
    }
}
"""


# 대역의 getFilesDir는 java.io.tmpdir다. 함께 도는 다른 묶음의 같은 시험과 화면 상태 파일을 나누지 않게 따로 준다.
PRIVATE = "-Djava.io.tmpdir="


class DipoOwnerRegressionTest(unittest.TestCase):
    def test_unclassified_turn_owner_dispatch(self) -> None:
        from tests.core.test_route_silence import compile_fixture
        from tools.build import jdk, lane_host_main

        with tempfile.TemporaryDirectory() as tmp:
            work = pathlib.Path(tmp)
            driver = work / "UnclassifiedTurnTest.java"
            driver.write_text(UNCLASSIFIED_TURN_TEST, encoding="utf-8", newline="\n")
            classes = compile_fixture(work, extra=[driver])
            run = subprocess.run([jdk("java"), PRIVATE + tmp, "-Xverify:all", "-Xcheck:jni", "-cp", str(classes),
                                  *lane_host_main("com.ev6.cpwl.UnclassifiedTurnTest", aa=False)],
                                 cwd=work, capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertIn("unclassified-turn-dispatch=ok", run.stdout)

    def test_timed_day_night_uses_oem_sender_in_all_modes(self) -> None:
        from tests.core.test_route_silence import compile_fixture
        from tools.build import jdk, lane_host_main

        with tempfile.TemporaryDirectory() as tmp:
            classes = compile_fixture(pathlib.Path(tmp))
            main = lane_host_main("com.ev6.cpwl.OwnerRegressionSuite", "timed-night", aa=False)
            run = subprocess.run([jdk("java"), PRIVATE + tmp, "-cp", str(classes), *main],
                                 cwd=tmp, capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertIn("timed-night-signal=ok", run.stdout)
            self.assertIn("video-setup-watch=ok", run.stdout)

    def test_f08_presaved_pinned_appearance_on_session_start(self) -> None:
        from tests.core.test_route_silence import compile_fixture
        from tools.build import jdk

        with tempfile.TemporaryDirectory() as tmp:
            classes = compile_fixture(pathlib.Path(tmp))
            for scenario in ("light", "dark", "retry", "auto", "auto-known",
                             "override-unknown", "override-known", "override-foreign"):
                with self.subTest(scenario=scenario):
                    run = subprocess.run([jdk("java"), PRIVATE + tmp, "-cp", str(classes), "com.ev6.cpwl.OwnerRegressionSuite",
                                          "presaved-appearance", scenario], capture_output=True, text=True, timeout=30)
                    self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

    def test_f08_pinned_appearance_before_car_callback(self) -> None:
        from tests.core.test_route_silence import compile_fixture
        from tools.build import jdk

        with tempfile.TemporaryDirectory() as tmp:
            classes = compile_fixture(pathlib.Path(tmp))
            run = subprocess.run([jdk("java"), PRIVATE + tmp, "-cp", str(classes), "com.ev6.cpwl.OwnerRegressionSuite",
                                  "appearance-before-car"], capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertIn("pinned-appearance-before-car=ok", run.stdout)

    def test_lane_dispatch_lifecycle_and_display_bound(self) -> None:
        from tests.core.test_route_silence import compile_fixture
        from tools.build import jdk, lane_host_main

        with tempfile.TemporaryDirectory() as tmp:
            work = pathlib.Path(tmp)
            driver = work / "LaneDispatchTest.java"
            driver.write_text(LANE_DISPATCH_TEST, encoding="utf-8", newline="\n")
            classes = compile_fixture(work, extra=[driver])
            run = subprocess.run([jdk("java"), PRIVATE + tmp, "-Xcheck:jni", "-cp", str(classes),
                                  *lane_host_main("com.ev6.cpwl.LaneDispatchTest", aa=False)],
                                 cwd=work, capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertNotIn("WARNING in native method", run.stdout + run.stderr)
            self.assertIn("lane-dispatch-and-display-bound=ok", run.stdout)

    def test_smali_forbidden_opcodes(self) -> None:
        """Owner, Delete and the appearance helpers must be free of these API 18 porter hazards."""
        import re

        from tools.build import built_smali_dir

        owner = built_smali_dir("kr-projection-owner")
        owner_smali_dir = owner / "com/ev6/cpwl"
        delete_smali_dir = built_smali_dir("kr-projection-delete") / "com/android/settings2/bluetooth"
        cpc_dir = owner / "kr/danpung/cpc"
        forbidden = re.compile(r"^(?:add-int/2addr|xor-int\S*)\s")

        violations: list[str] = []
        for directory, name in ((owner_smali_dir, "DanpungProjectionOwner"), (delete_smali_dir, "DanpungProjectionDelete")):
            self.assertTrue((directory / (name + ".smali")).is_file(), f"생성 클래스 누락: {name}")
        classes = [*owner_smali_dir.glob("*.smali"), *delete_smali_dir.glob("*.smali"),
                   cpc_dir / "CpAppearance.smali", cpc_dir / "CarPlayPolicy$UiSyncPrefs.smali",
                   owner / "kr/danpung/dnative/DCarPlayBridge.smali"]
        self.assertIn("DCarPlayBridge;->uiSyncStep", (cpc_dir / "ThemeChannels.smali").read_text(encoding="utf-8"))
        for path in sorted(classes):
            method = ""
            for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
                stripped = line.strip()
                if stripped.startswith(".method "):
                    method = stripped
                if forbidden.match(stripped):
                    violations.append(f"{path.name}:{lineno} ({method}): {stripped}")
        self.assertEqual(violations, [], "Forbidden Dalvik API 19 opcodes found:\n" + "\n".join(violations))

    def test_all_owner_and_delete_regressions(self) -> None:
        from tools.build import ensure_wireless_host, javac, jdk

        ensure_wireless_host()
        java = jdk("java")

        with tempfile.TemporaryDirectory(prefix="dp-dipo-owner-test-") as tmp:
            tmp_path = pathlib.Path(tmp)
            src_dir = tmp_path / "src"
            cls_dir = tmp_path / "classes"
            cls_dir.mkdir()

            java_files: list[str] = []
            for rel, body in STUBS.items():
                dest = src_dir / rel
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_text(body, encoding="utf-8", newline="\n")
                java_files.append(str(dest))

            # Exercise the real owner queue with a counting turn sink, including dequeued stale callbacks.
            retry_sink = src_dir / "kr/danpung/DanpungCpTurn.java"
            retry_sink.parent.mkdir(parents=True, exist_ok=True)
            retry_sink.write_text("""package kr.danpung;
public final class DanpungCpTurn {
    public static int calls;
    public static void retryPendingClear(Object output, java.util.concurrent.Callable<Boolean> guard) throws Exception {
        if (guard == null || !Boolean.TRUE.equals(guard.call())) throw new AssertionError("missing live clear guard");
        calls++;
    }
    public static int dispatchSignal(Object output, Object message) { return ((Integer)message).intValue(); }
    public static boolean routeKeepalive(Object output, Object message) { return false; }
}
""", encoding="utf-8", newline="\n")
            java_files.append(str(retry_sink))
            retry_test = src_dir / "com/ev6/cpwl/ClearRetryTest.java"
            retry_test.write_text(CLEAR_RETRY_TEST, encoding="utf-8", newline="\n")
            java_files.append(str(retry_test))

            main_dest = src_dir / "com" / "ev6" / "cpwl" / "OwnerRegressionSuite.java"
            main_dest.parent.mkdir(parents=True, exist_ok=True)
            main_dest.write_text(TEST_MAIN_JAVA, encoding="utf-8", newline="\n")
            java_files.append(str(main_dest))
            java_files.append(str(OWNER_SRC))
            java_files.append(str(WIRELESS_SRC))
            java_files.append(str(DELETE_SRC))

            comp = javac(
                ["-encoding", "UTF-8", "-Xlint:none", "-d", str(cls_dir), *java_files],
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                comp.returncode,
                0,
                f"javac failed:\nSTDOUT:\n{comp.stdout}\nSTDERR:\n{comp.stderr}",
            )

            run = subprocess.run(
                [java, PRIVATE + str(cls_dir), "-cp", str(cls_dir), "com.ev6.cpwl.OwnerRegressionSuite"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                run.returncode,
                0,
                f"OwnerRegressionSuite failed:\nSTDOUT:\n{run.stdout}\nSTDERR:\n{run.stderr}",
            )
            self.assertIn("ALL 40 REGRESSION SUITES PASSED", run.stdout)
            self.assertIn("auto-appearance-follows-car=ok", run.stdout)
            self.assertIn("dim-fallback-and-telemetry=ok", run.stdout)
            for line in ("PASS fresh1_no_aa_new_iphone", "PASS fresh2_aa_new_iphone_takes_over",
                         "PASS fresh3_aa_existing_iphone_blocked", "PASS fresh4_aa_non_cp_bond_keeps_aa",
                         "PASS fresh5_early_btcm_rebootstraps_once"):
                self.assertIn(line, run.stdout)
            retry = subprocess.run([java, PRIVATE + str(cls_dir), "-cp", str(cls_dir), "com.ev6.cpwl.ClearRetryTest"],
                                   capture_output=True, text=True)
            self.assertEqual(retry.returncode, 0, retry.stderr)
            self.assertIn("clear-retry=ok", retry.stdout)


if __name__ == "__main__":
    unittest.main()
