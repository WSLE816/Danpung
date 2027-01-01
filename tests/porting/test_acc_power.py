"""Replay vehicle shutdown and reactivation without using a phone or a live vehicle."""
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import os
import subprocess
import sys
import tempfile
import unittest
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools.build import compile_java, ensure_wireless_host, jdk
from tools import package_format as fmt


def phone_products(work, compiled):
    """Never let host app classes supply a missing method during a restored DEX run."""
    yield "javac", compiled
    if not (archive := os.getenv("DANPUNG_CP_TEST_ARCHIVE")):
        return
    from tests.core.candidate_artifacts import translate_rail
    from tests.core.test_cp33_dclimate_rail import archive_dex
    with ZipFile(archive) as outer:
        members = fmt.read_zip(outer.read("packages/danpung.zip"))
    seen = set()
    for label, dex in archive_dex(archive, members, "PhoneProjection"):
        tag = sha256(dex).hexdigest()
        if tag in seen:
            continue
        seen.add(tag)
        restored = work / f"phone-{tag[:16]}.jar"
        translate_rail(dex, "PhoneProjection", restored, roots=("kr/danpung/usbexisting/",))
        yield label, restored
    if not seen:
        raise AssertionError("candidate has no restored PhoneProjection DEX")


class AccPower(unittest.TestCase):
    @unittest.skipUnless(sys.platform == "linux" and os.environ.get("DANPUNG_ANDROID_JAR"),
                         "Linux abstract sockets and Android API 18 required")
    def test_older_observation_cannot_replace_a_newer_selection(self):
        import select
        import socket
        import struct

        ensure_wireless_host()
        api = Path(os.environ["DANPUNG_ANDROID_JAR"])
        with tempfile.TemporaryDirectory() as tmp, socket.socket(socket.AF_UNIX) as peer:
            work = Path(tmp)
            product, harness = work / "product", work / "harness"
            compile_java((ROOT / "src/kr-usbwifi-existing").rglob("*.java"), product, [api])
            compile_java([ROOT / "tests/porting/PendingObservation.java"], harness, [product, api])
            (work / "sys.danpung.hub").write_text("1;273;0;0;0;0;0")
            peer.bind("\0danpung.hub.v1")
            peer.listen(32)
            for label, phone in phone_products(work, product):
                with self.subTest(product=label):
                    cp = os.pathsep.join(map(str, (harness, phone, api)))
                    subprocess.run([jdk("java"), "-Xverify:all", "-cp", cp, "kr.danpung.usbexisting.PendingObservation"],
                                   env=dict(os.environ, DANPUNG_HUB_HOST_MOCK=tmp), cwd=work, check=True, timeout=25)
                    observed = []
                    while select.select([peer], [], [], 0)[0]:
                        with peer.accept()[0] as client:
                            client.settimeout(1)
                            data = client.recv(32, socket.MSG_WAITALL)
                            magic, epoch, role, seq, flags, _, generation = struct.unpack("<4sIIIIIQ", data)
                            self.assertEqual((magic, epoch, role, seq), (b"DWH1", 273, 1, len(observed) + 1))
                            observed.append((generation, flags))
                    self.assertEqual(observed, [(1, 17), (1, 0), (2, 18), (2, 0), (3, 17)])

    @unittest.skipUnless(os.environ.get("DANPUNG_ANDROID_JAR"), "Android API 18 jar required")
    def test_delayed_property_coalesces_and_retires(self):
        api = Path(os.environ["DANPUNG_ANDROID_JAR"])
        ensure_wireless_host()
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            prop = work / "SystemProperties.java"
            prop.write_text("""package android.os;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
public final class SystemProperties {
    public static volatile int writes, errors, drops, unexpected;
    public static volatile String stored = "";
    public static volatile CountDownLatch entered, release;
    public static void block() {
        entered = new CountDownLatch(1);
        release = new CountDownLatch(1);
    }
    public static String get(String key, String fallback) {
        return "sys.danpung.ppswitch".equals(key) ? stored : fallback;
    }
    public static void set(String key, String value) throws Exception {
        if (!"sys.danpung.ppswitch".equals(key)) { unexpected++; return; }
        writes++;
        entered.countDown();
        if (!release.await(3,TimeUnit.SECONDS)) throw new AssertionError("writer blocked");
        if (errors>0) { errors--; throw new IllegalStateException(); }
        if (drops>0) { drops--; return; }
        stored = value;
    }
}""", encoding="utf-8", newline="\n")
            product = work / "product"
            compile_java((ROOT / "src/kr-usbwifi-existing").rglob("*.java"), product, [api])
            harness = work / "harness"
            compile_java([prop, ROOT / "tests/porting/SwitchPublication.java"], harness, [product, api])
            for label, phone in phone_products(work, product):
                with self.subTest(product=label):
                    cp = os.pathsep.join(map(str, (harness, phone, api)))
                    subprocess.run([jdk("java"), "-Xverify:all", "-cp", cp, "kr.danpung.usbexisting.SwitchPublication"],
                                   cwd=work, check=True, timeout=20)

    @unittest.skipUnless(os.environ.get("DANPUNG_ANDROID_JAR"), "Android API 18 jar required")
    def test_provider_suspends_once_and_keeps_first_ready_deadline(self):
        api = Path(os.environ["DANPUNG_ANDROID_JAR"])
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            props = work / "SystemProperties.java"
            props.write_text("""package android.os;
public class SystemProperties {
    public static int reads, writes;
    public static boolean loseWrite;
    public static String value = "0", generation = "", discovery = "";
    public static String get(String name, String fallback) {
        reads++;
        if ("sys.danpung.accgen".equals(name)) return generation;
        if ("sys.danpung.grt.ap".equals(name)) return discovery;
        if (!"sys.danpung.accstop".equals(name)) throw new AssertionError(name);
        if (value == null) throw new IllegalStateException();
        return value;
    }
    public static void set(String name, String text) {
        if (!"sys.danpung.grt.ap".equals(name)) throw new AssertionError(name);
        writes++;
        if (!loseWrite) discovery = text;
    }
}""", encoding="utf-8", newline="\n")
            probe = work / "ProviderPowerTest.java"
            probe.write_text("""package kr.danpung.grt;
import android.os.SystemProperties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
public class ProviderPowerTest implements ProviderCore.Clock, ProviderCore.Probe {
    long ms;
    int clocks, radio, ap;
    boolean stopDuringAp, cycleDuringAp, builtinAfterProbe;
    CountDownLatch probing, finish;
    void waitFor(CountDownLatch latch) {
        try { check(latch.await(2,TimeUnit.SECONDS)); }
        catch(InterruptedException interrupted) { throw new AssertionError(interrupted); }
    }
    final ProviderCore core = new ProviderCore(this, this, 1);
    final ProviderMain.Power power = new ProviderMain.Power();
    int changeOnRead;
    public long now() {
        clocks++;
        int change=changeOnRead;
        changeOnRead=0;
        if(change==1)SystemProperties.value="1";
        if(change==2)SystemProperties.generation="7";
        if(change==3)core.stop();
        return ms;
    }
    public int builtin() {
        radio++;
        return builtinAfterProbe&&ap>0?ProviderCore.BUILTIN_YES:ProviderCore.BUILTIN_NO;
    }
    public ProviderCore.Sample ap() {
        ap++;
        if (probing != null) {
            probing.countDown();
            waitFor(finish);
        }
        if (stopDuringAp) SystemProperties.value = "1";
        if (cycleDuringAp) SystemProperties.generation = "21";
        return new ProviderCore.Sample(new ProviderCore.Candidate("rtwlan0", "TestAP",
            "synthetic-only", "02:00:00:00:00:11", "192.168.43.1", 24, 2437, 6, "fixture"));
    }
    void check(boolean ok) {
        if (!ok) throw new AssertionError("ms=" + ms + " clocks=" + clocks + " radio=" + radio
                + " ap=" + ap + " status=" + core.snapshot().status + " reads=" + SystemProperties.reads
                + " writes=" + SystemProperties.writes);
    }
    void connect() {
        for (int i=0; i<=6; i++,ms+=ProviderCore.POLL_MS) {
            int before=radio, samples=ap;
            check((power.poll(core).status == ProviderCore.READY) == (i==6));
            // Both samples that can grant an external lease require a
            // second built-in observation after the external probe.
            check(ap-samples==(i<5?0:1));
            check(radio-before==(i<5?1:2));
        }
    }
    void radioChangesDuringProbe() {
        builtinAfterProbe=true;
        for(int i=0;i<5;i++,ms+=ProviderCore.POLL_MS)
            check(power.poll(core).candidate==null);
        ProviderCore.Snapshot result=power.poll(core);
        check(result.status==ProviderCore.BUILTIN_PRESENT && result.candidate==null);
        check(radio==7&&ap==1);
    }
    void test() {
        check(ProviderCore.POLL_MS == 1000L);
        connect();
        SystemProperties.value="1";
        ProviderCore.Snapshot held=power.client(core);
        check(held.candidate==null && held.status==ProviderCore.BUILTIN_UNKNOWN);
        int start=clocks, reads=SystemProperties.reads;
        for (int i=0;i<3600;i++,ms+=1000) check(power.poll(core)==held);
        check(SystemProperties.reads-reads==3600);
        for (String value : new String[]{"1", "", null, "7", "unknown"}) {
            SystemProperties.value=value;
            check(power.poll(core)==held && power.client(core)==held);
        }
        check(start==clocks && radio==9 && ap==2);
        SystemProperties.value="0";
        connect();
        check(radio==18 && ap==4);
        SystemProperties.value="1";
        check(power.poll(core)!=held);
        SystemProperties.value="0";
        connect();
        stopDuringAp=true;
        ProviderCore.Snapshot interrupted=power.poll(core);
        check(interrupted.candidate==null && interrupted.status==ProviderCore.BUILTIN_UNKNOWN);
        check(power.client(core)==interrupted);
        int parked=ap;
        for(int i=0;i<100;i++)check(power.poll(core)==interrupted);
        check(ap==parked);
        stopDuringAp=false;
        SystemProperties.value="0";
        check(power.client(core).candidate==null);
        long begin=System.nanoTime();
        power.awaitPoll(); // resume came between publishing the parked snapshot and sleeping
        check(System.nanoTime()-begin<750000000L);
        connect();
        ProviderCore.Snapshot lease=core.snapshot();
        SystemProperties.value="1";
        check(power.client(core).candidate==null && !power.canPublish(lease));
        SystemProperties.value="0";
        check(power.client(core).candidate==null && !power.canPublish(lease));
        connect();
        check(core.snapshot().generation>lease.generation);
    }
    void rapidResume() {
        connect();
        ProviderCore.Snapshot old = core.snapshot();
        SystemProperties.generation = "1";
        check(power.client(core).candidate == null);
        check(!power.canPublish(old));
        connect();
        check(core.snapshot().generation > old.generation);
        for (String invalid : new String[]{"", "-1", "000000001", "a1", "1", "00000001"}) {
            SystemProperties.generation = invalid;
            check(power.client(core).candidate != null);
        }
        SystemProperties.generation = "20";
        check(!power.canPublish(core.snapshot()));
        check(power.client(core).candidate == null);
        connect();
        cycleDuringAp = true;
        check(power.poll(core).candidate == null);
        check(power.client(core).candidate == null);
        cycleDuringAp = false;
        connect();
    }
    void changedDuringSnapshot(int change) {
        SystemProperties.value="0";
        SystemProperties.generation="";
        connect();
        changeOnRead=change;
        ProviderCore.Snapshot result=power.client(core);
        if(result.candidate!=null||result.status==ProviderCore.READY)
            throw new AssertionError("served retired grant at snapshot, change="+change);
        if(change==3)check(result.status==ProviderCore.STOPPING);
        SystemProperties.value="0";
        SystemProperties.generation="";
    }
    void concurrentClient() throws Exception {
        connect();
        final ProviderCore.Snapshot previous = core.snapshot();
        final AtomicReference<ProviderCore.Snapshot> result = new AtomicReference<ProviderCore.Snapshot>();
        probing = new CountDownLatch(1);
        finish = new CountDownLatch(1);
        Thread worker = new Thread(new Runnable() {
            public void run() { result.set(power.poll(core)); }
        });
        worker.setDaemon(true);
        worker.start();
        try {
            waitFor(probing);
            check(power.client(core) == previous); // no AP probe lock on the healthy path
            SystemProperties.generation = "22";
            check(!power.canPublish(previous));
        } finally { finish.countDown(); }
        worker.join(2000);
        check(!worker.isAlive() && result.get() != null && result.get().candidate == null);
        check(power.client(core).candidate == null && !power.canPublish(previous));
        probing = finish = null;
        connect();
    }
    void announcements() {
        String first = core.snapshot().discovery();
        for(int i=0;i<3600;i++) SystemProbe.publish(first);
        System.out.println("identical announcements=3600 property writes=" + SystemProperties.writes);
        check(SystemProperties.writes == 1 && first.equals(SystemProperties.discovery));
        // Replacement, a silently ignored write and a one-millisecond renewal.
        SystemProperties.discovery = "";
        SystemProperties.loseWrite = true;
        check(!SystemProbe.publish(first));
        SystemProperties.loseWrite = false;
        check(SystemProbe.publish(first));
        check(SystemProperties.writes == 3 && first.equals(SystemProperties.discovery));
        connect();
        String ready = core.snapshot().discovery();
        SystemProbe.publish(ready);
        ms++;
        String renewed = power.poll(core).discovery();
        SystemProbe.publish(renewed);
        check(!ready.equals(renewed) && renewed.equals(SystemProperties.discovery));
        check(SystemProperties.writes == 5);
    }
    public static void main(String[] args) throws Exception {
        new ProviderPowerTest().radioChangesDuringProbe();
        new ProviderPowerTest().test();
        new ProviderPowerTest().rapidResume();
        new ProviderPowerTest().concurrentClient();
        new ProviderPowerTest().announcements();
        String stale="";
        for(int change=0;change<4;change++){
            try{
                ProviderPowerTest probe=new ProviderPowerTest();
                if(change==0){
                    probe.connect();
                    checkLive(probe.power.client(probe.core));
                }else probe.changedDuringSnapshot(change);
            }catch(AssertionError error){stale+=" "+change+"="+error.getMessage();}
        }
        if(!stale.isEmpty())throw new AssertionError(stale);
    }
    static void checkLive(ProviderCore.Snapshot snapshot) {
        if(snapshot.candidate==null||snapshot.status!=ProviderCore.READY)throw new AssertionError("missing live lease");
    }
}""", encoding="utf-8", newline="\n")
            product = work / "product"
            ensure_wireless_host()
            files = [*list((ROOT / "src/dp-usbwifi/kr").rglob("*.java")), props, probe,
                     ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"]
            compile_java(files, product, [api])

            def run(*paths):
                subprocess.run([jdk("java"), "-Xverify:all", "-cp", os.pathsep.join(map(str, (*paths, api))),
                                "kr.danpung.grt.ProviderPowerTest"], cwd=work, check=True, timeout=15)

            run(product)
            # Repeat with no javac product classes on the classpath. Only the
            # SystemProperties stand-in and the probe come from host sources.
            if archive := os.getenv("DANPUNG_CP_TEST_ARCHIVE"):
                with ZipFile(archive) as outer, ZipFile(BytesIO(outer.read("packages/danpung.zip"))) as payload:
                    component = payload.read("dp-usbwifi/provider.jar")
            elif jar := os.getenv("DANPUNG_PROVIDER_JAR"):
                component = Path(jar).read_bytes()
            else:
                return
            from tests.core.candidate_artifacts import translate_rail
            pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
            self.assertEqual(sha256(component).hexdigest(), pins["dp-usbwifi/provider.jar"])
            restored = work / "provider-restored.jar"
            with ZipFile(BytesIO(component)) as dex:
                translate_rail(dex.read("classes.dex"), "provider", restored, roots=(
                    "kr/danpung/grt/", "kr/danpung/usbexisting/WirelessPolicy"))
            # Enjarify preserves the nested binary names without javac's
            # InnerClasses metadata. Keep only the two compiled test types.
            harness = work / "harness.jar"
            with ZipFile(harness, "w") as output:
                for path in product.rglob("*.class"):
                    name = path.relative_to(product).as_posix()
                    if name == "android/os/SystemProperties.class" or name.startswith(
                            "kr/danpung/grt/ProviderPowerTest"):
                        output.write(path, name)
            run(restored, harness)

    @unittest.skipUnless(os.environ.get("DANPUNG_ANDROID_JAR"), "Android API 18 jar required")
    def test_cache_authority_and_resume(self):
        api = Path(os.environ["DANPUNG_ANDROID_JAR"])
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            product = work / "pp"
            compile_java(list((ROOT / "src/kr-usbwifi-existing").rglob("*.java")), product, [api])
            sources = {
                "android.os.IBinder": "public interface IBinder {}",
                "android.os.ServiceManager": """
public class ServiceManager implements IBinder {
    public static boolean online = true;
    public static IBinder getService(String name) {
        return online && name.equals("com.hkmc.micom.power") ? new ServiceManager() : null;
    }
}""",
                "com.hkmc.power.IMicomPowerService": """
public class IMicomPowerService {
    public static int state;
    public int getPowerStatus() { return state; }
    public static class Stub {
        public static IMicomPowerService asInterface(android.os.IBinder b) { return new IMicomPowerService(); }
    }
}""",
                "android.content.BroadcastReceiver": """
public abstract class BroadcastReceiver { public abstract void onReceive(Context c, Intent i); }""",
                "android.content.Context": """
public abstract class Context {
    public abstract Intent registerReceiver(BroadcastReceiver r, IntentFilter f, String perm, android.os.Handler h);
    public abstract void unregisterReceiver(BroadcastReceiver r);
    public abstract void sendBroadcast(Intent i);
}""",
                "android.content.IntentFilter": """
public class IntentFilter {
    public final String action;
    public IntentFilter(String action) { this.action=action; }
    public void addAction(String action) {}
}""",
                "android.os.Handler": """
public class Handler {
    public Handler(Looper looper) {}
    public boolean post(Runnable r) { r.run(); return true; }
}""",
                "com.daudio.app.phoneprojection.d": """
public class d { public static int ea() { return 7; } }""",
                "com.daudio.app.phoneprojection.wireless.service.WirelessPhoneProjectionService": """
public class WirelessPhoneProjectionService extends kr.danpung.usbexisting.PhonePowerLifecycle.Registration {}""",
                "kr.danpung.usbexisting.AccProbe": """
import android.os.*;
import android.content.*;
import com.hkmc.power.IMicomPowerService;
public class AccProbe {
    static String stop="sys.danpung.accstop", test="sys.danpung.lighttest";
    static void check(String key,String expected) {
        if(!SystemProperties.get(key,"").equals(expected))throw new AssertionError(key+" expected "+expected);
    }
    static void profileMatrix(BroadcastReceiver r,Intent event,String[] profiles) {
        String product="ro.build.product", target="ro.mobis.targetdir", onebin="ro.mobis.onebindir";
        for(String spec:profiles) {
            String[] row=spec.split(":");
            String name=row[0],model=row[1];
            SystemProperties.set(product,name);
            SystemProperties.set(target,"/system/onebin/"+model+"/");
            SystemProperties.set(onebin,model);
            for(int state:new int[]{7,255}) {
                IMicomPowerService.state=0;
                r.onReceive(null,event);check(stop,"0");
                SystemProperties.set(test,"5678");
                String[] slots={"sys.danpung.maptheme","sys.danpung.mtfirst","sys.danpung.mtaa","sys.danpung.mtcp"};
                for(String key:slots) SystemProperties.set(key,"before-stop");
                r.onReceive(null,event);
                for(String key:slots) check(key,"before-stop");
                IMicomPowerService.state=state;
                r.onReceive(null,event);check(stop,"1");check(test,"");
                for(String key:slots) check(key,"");
                // Intent extras are untrusted. Only the OEM cache can resume.
                IMicomPowerService.state=2;
                r.onReceive(null,event);check(stop,"1");
            }
            IMicomPowerService.state=0;
            for(String bad:new String[]{"ax1_kr".equals(model)?"nx4_kr":"ax1_kr","unknown_kr",
                    "/system/onebin/","/system/onebin/"+model+"//",model+" "}) {
                SystemProperties.set(onebin,bad);
                r.onReceive(null,event);check(stop,"1");
            }
            SystemProperties.set(onebin,"");
            SystemProperties.set(target,"");
            r.onReceive(null,event);
            boolean needsModel=name.startsWith("HYUNDAI.")||name.startsWith("ECOHMC.")||name.startsWith("ECOHMCSE.")
                    ||name.startsWith("CVEV.")||name.startsWith("ECOKMC.")
                    ||(name.startsWith("CEEV.")&&name.contains(".V040."));
            check(stop,needsModel?"1":"0");
            SystemProperties.set(onebin,model);
            r.onReceive(null,event);check(stop,"0");
        }
        SystemProperties.set(test,"987");
        IMicomPowerService.state=255;
        for(String bad:new String[]{"CEEV.KOR.0000.V040.001.261104","NEEV.KOR.0000.V041.001.261103",
                "NEEV.USA.S5W_M.V039.001.260902","NEEV.KOR.0000.V039.001.261103","NEEV.KOR.0000.V040.001.261104",
                "NEEV.KOR.X.V040.001.261103","OTHER.KOR.0000.V039.001.260902"}) {
            SystemProperties.set(product,bad);
            SystemProperties.set(onebin,bad.startsWith("CEEV.")?"ceev_kr":"neev_kr");
            r.onReceive(null,event);check(stop,"0");check(test,"987");
        }
    }
    public static void main(String[] args) throws Exception {
        Class<?> owner=DanpungPendingSwitch.class;
        java.lang.reflect.Constructor<?> ctor=Class.forName(owner.getName()+"$BtSteps").getDeclaredConstructor();
        ctor.setAccessible(true);
        BroadcastReceiver r=(BroadcastReceiver)ctor.newInstance();
        java.lang.reflect.Field active=owner.getDeclaredField("btReceiver");
        active.setAccessible(true);
        active.set(null,r);
        Intent event=new Intent("com.hkmc.intent.action.ACTION_ACC_STATUS_CHANGED") {
            @Override public int getIntExtra(String key,int fallback) { return 255; }
        };
        String product="ro.build.product";
        SystemProperties.set(test,"123");
        IMicomPowerService.state=255;
        SystemProperties.set(product,"NEEV.KOR.0000.V041.001.261103");
        ((Runnable)r).run();check(stop,"");check(test,"123");
        SystemProperties.set(product,"ECOHMC.KOR.S5W_M.V040.001.261103");
        r.onReceive(null,event);check(stop,"");
        SystemProperties.set("ro.mobis.targetdir","/system/onebin/neev_kr");
        IMicomPowerService.state=0;
        r.onReceive(null,event);check(stop,"0");check(test,"123");
        IMicomPowerService.state=7;
        r.onReceive(null,event);check(stop,"1");check(test,"");
        IMicomPowerService.state=0;
        ServiceManager.online=false;
        r.onReceive(null,event);check(stop,"1");
        ServiceManager.online=true;
        for(int value:new int[]{1,2,5,6,8,99,-1}) {
            IMicomPowerService.state=value;
            r.onReceive(null,event);check(stop,"1");
        }
        IMicomPowerService.state=0;
        r.onReceive(null,new Intent("android.intent.action.SCREEN_ON"));check(stop,"0");
        SystemProperties.set(product,"NEEV.KOR.0000.V040.001.261103");
        IMicomPowerService.state=255;
        SystemProperties.set("ro.mobis.onebindir","ax1_kr");
        r.onReceive(null,event);check(stop,"0");
        SystemProperties.set("ro.mobis.onebindir","");
        r.onReceive(null,event);check(stop,"1");
        profileMatrix(r,event,args);
        SystemProperties.set(product,"NEEV.KOR.0000.V040.001.261103");
        r.onReceive(null,event);check(stop,"1");
        active.set(null,null);
        IMicomPowerService.state=0;
        ((Runnable)r).run();check(stop,"1");
    }
}""",
            }
            files = [ROOT / ("tests/lanes/stubs/android/os/" + x + ".java")
                     for x in ("SystemClock", "SystemProperties", "HandlerThread", "Looper")]
            files.extend(ROOT / "tests/lanes/stubs/android" / name for name in ("content/Intent.java", "util/Log.java"))
            files.append(ROOT / "tests/porting/PhonePowerLifecycle.java")
            for qname, body in sources.items():
                package, name = qname.rsplit(".", 1)
                source = work / (name + ".java")
                source.write_text("package " + package + ";\n" + body + "\n", encoding="utf-8", newline="\n")
                files.append(source)
            mocks = work / "mocks"
            compile_java(files, mocks, [product, api])
            profiles = []
            for pid in fmt.OFFICIAL_PROFILES.values():
                profile = json.loads((ROOT / "profiles" / pid / "profile.json").read_bytes())
                profiles.extend(f"{name}:{profile['model']}" for name in profile["selectors"])
            self.assertEqual(len(set(profiles)), 36)
            ensure_wireless_host()
            for label, phone in phone_products(work, product):
                cp = os.pathsep.join(map(str, (mocks, phone, api)))
                with self.subTest(product=label):
                    subprocess.run([jdk("java"), "-Xverify:all", "-cp", cp, "kr.danpung.usbexisting.AccProbe",
                                    *profiles], cwd=work, check=True, timeout=15)
                for case in ("handoff", "reentrant", "repair", "stop", "ev6", "map"):
                    with self.subTest(product=label, case=case):
                        subprocess.run([jdk("java"), "-Xverify:all", "-cp", cp,
                                        "kr.danpung.usbexisting.PhonePowerLifecycle", case], cwd=work, check=True, timeout=15)
