"""Replay vehicle shutdown and reactivation without using a phone or a live vehicle."""
import json
from pathlib import Path
import os
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools.build import compile_java, jdk
from tools import package_format as fmt


class AccPower(unittest.TestCase):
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
                "android.content.Intent": """
public class Intent {
    private final String action;
    public Intent(String a) { action=a; }
    public String getAction() { return action; }
    public int getIntExtra(String key,int fallback) { return 255; }
}""",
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
                IMicomPowerService.state=state;
                r.onReceive(null,event);check(stop,"1");check(test,"");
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
            check(stop,name.startsWith("HYUNDAI.")||name.startsWith("ECOHMC.")||name.startsWith("ECOHMCSE.")?"1":"0");
            SystemProperties.set(onebin,model);
            r.onReceive(null,event);check(stop,"0");
        }
        SystemProperties.set(test,"987");
        IMicomPowerService.state=255;
        for(String bad:new String[]{"CEEV.KOR.0000.V040.001.261103","NEEV.KOR.0000.V041.001.261103",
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
        Intent event=new Intent("com.hkmc.intent.action.ACTION_ACC_STATUS_CHANGED");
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
                     for x in ("SystemClock", "SystemProperties")]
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
            self.assertEqual(len(set(profiles)), 28)
            subprocess.run([jdk("java"), "-cp", os.pathsep.join(map(str, (mocks, product, api))),
                            "kr.danpung.usbexisting.AccProbe", *profiles], cwd=work, check=True, timeout=15)
