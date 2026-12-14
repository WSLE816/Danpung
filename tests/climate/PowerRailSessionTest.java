package kr.danpung;

import android.app.Activity;
import android.os.SystemProperties;
import android.view.View;
import com.google.android.projection.protocol.GalReceiver;
import com.google.android.projection.protocol.VendorExtensionBase;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import kr.danpung.dnative.AaClimateBridgeFixture;
import static kr.danpung.SmartSeatSessionTest.await;
import static kr.danpung.SmartSeatSessionTest.hex;

/** 실제 서비스 선언·그룹·구독·SET 및 DAaBridge(DCL1) 경유 DCC4 왕복 검사. */
public final class PowerRailSessionTest {
    static final String PROP = "08908a80a901120412020104";
    static final String AUTO = "088a8a80a901120412020104";
    static void need(boolean v, String why) { if (!v) throw new AssertionError(why); }
    static int number(byte[] b, int[] pos) {
        int v=0;
        for (int i=0; i<5; i++) {
            int n=b[pos[0]++]&255; v|=(n&127)<<(7*i);
            if (n<128) return v;
        }
        throw new AssertionError("varint");
    }
    // Only the service/group/control envelope is decoded. Nested config values remain opaque.
    static List<Object> fields(byte[] b,int wanted) {
        List<Object> ret=new ArrayList<Object>(); int[] p={0};
        while(p[0]<b.length) {
            int tag=number(b,p); Object v;
            if ((tag&7)==0) v=number(b,p);
            else if ((tag&7)==2) {
                int n=number(b,p); need(n>=0 && n<=b.length-p[0],"field length");
                v=Arrays.copyOfRange(b,p[0],p[0]+n);p[0]+=n;
            } else throw new AssertionError("unexpected wire type");
            if ((tag>>>3)==wanted) ret.add(v);
        }
        return ret;
    }
    static Object one(byte[] b,int tag) { List<Object> v=fields(b,tag); need(v.size()==1,"field "+tag);return v.get(0); }
    static void checkHidden(byte[] group) {
        need((Integer)one(group,1)==1,"PRIMARY");
        for (Object x:fields(group,2)) {
            byte[] prop=(byte[])one((byte[])one((byte[])x,1),1);
            int id=(Integer)one(prop,1);
            need(id!=354419984 && id!=354419978,"POWER and AUTO have no standalone widget");
        }
    }
    static void checkService(DanpungCarControl svc,boolean hasFan) {
        byte[] entry=(byte[])one(hex(svc.getServiceName().substring(6)),1);
        need((Integer)one(entry,1)==13,"channel 13");
        byte[] desc=(byte[])one(entry,15);
        checkHidden((byte[])one((byte[])one(desc,2),3));
        int power=0;
        for (Object x:fields(desc,1)) {
            byte[] cfg=(byte[])x;
            if ((Integer)one(cfg,1)!=354419984) continue;
            need((Integer)one(cfg,3)==(hasFan?3:1),"POWER write access requires FAN_SPEED");
            power++;
        }
        need(power==1,"one POWER property per nonempty layout");
    }
    static String event(String prop,int level) {return "80050a0c"+prop+(level<0?"1802":"1202180"+level+"1801");}
    static void set(DanpungCarControl s,String prop,int value,boolean success) throws Exception {
        s.sent.clear();
        s.onMessage(hex("80010a0c"+prop+"1202180"+value));
        await(s,"80020a0c"+prop+(success?"1000":"10e6ffffffffffffffff01"));
    }
    public static void run(final int[] initial) throws Exception {
        SmartSeatSessionTest.installWindowsRename();
        final int fan=DanpungAaClimateClient.FAN, ops=DanpungAaClimateClient.OPERABLE, bit=1<<19;
        final int auto=DanpungAaClimateClient.AUTO, policy=DanpungAaClimateClient.CAN_WRITE;
        final int[] state=initial.clone(), writes={0}, autoWrites={0}; final boolean[] live={false};
        File old=DanpungCarControl.layoutFile, layout=File.createTempFile("aa-power",".txt");
        Activity act=new Activity(); String active=SystemProperties.get(DanpungCarControl.KEY);
        Constructor<GalReceiver> ctor=GalReceiver.class.getDeclaredConstructor();ctor.setAccessible(true);
        GalReceiver receiver=ctor.newInstance();
        try {
            DanpungCarControl.layoutFile=layout;
            SystemProperties.set(DanpungCarControl.KEY,"1");
            DanpungCarControl.resumed(act,new SmartSeatSessionTest.Focus(),new View());
            // GPM의 유일한 공조 경로: DanpungAaClimateClient → DAaBridge → libDAA(대역) → DCore(대역).
            AaClimateBridgeFixture.install(new AaClimateBridgeFixture.Daemon() {
                public int[] reply(int op,int expected) {
                    synchronized(state) {
                        if (!live[0]) return null; // 데몬 무응답: status 3(WHY 12), 쓰기 재전송 없음
                        if(op==12) {
                            need(expected==state[auto] && (expected==0 || expected==1),"op12 comparison");
                            state[auto]=1-expected; autoWrites[0]++;
                        } else if(op!=0) {
                            need(op==19 && expected==state[fan] && (state[ops]&bit)!=0,"op19 comparison");
                            state[fan]=expected==0?8:0; writes[0]++;
                        }
                        int[] words=state.clone(); words[0]=op==0?0:1;
                        return words;
                    }
                }
            });
            String[] layouts={"1","2","3","4","5","6","7","v2:compact:-:POWER","v2:stepper:AC,POWER,FAN_DIR:-",
                "v2:stepper:-:POWER,AC","v2:compact:-:FAN_SPEED,POWER,AC","v2:stepper:-:AC,POWER",
                "v2:compact:POWER,SMART_SEAT_DRV:FAN_SPEED","v2:stepper:AC,POWER:-","v2:stepper:AC:-","v2:stepper:POWER:-",
                "v2:compact:AC:POWER","v2:compact:FAN_SPEED:-"};
            for(int i=0;i<layouts.length;i++) {
                Files.write(layout.toPath(),layouts[i].getBytes(StandardCharsets.US_ASCII));
                VendorExtensionBase.registered=null;
                DanpungCarControl.start(receiver,i+1,act);
                DanpungCarControl svc=(DanpungCarControl)VendorExtensionBase.registered;
                int[] spec=DanpungCcProto.parseLayout(layouts[i]);
                if(DanpungCcProto.isEmptyLayout(spec)) {
                    need(svc==null,"POWER-only layout has no endpoint");
                    continue;
                }
                need(svc!=null,"endpoint registered " + layouts[i]);
                checkService(svc,DanpungCcProto.hasPair(spec,2));
                if(i==layouts.length-2) {
                    synchronized(state){state[fan]=1;state[ops]|=bit;live[0]=true;}
                    svc.onChannelOpened();
                    svc.onMessage(hex("80030a0c"+PROP));await(svc,event(PROP,1));
                    set(svc,PROP,0,false);
                    need(writes[0]==0,"POWER stays read-only without a fan");
                    synchronized(state){live[0]=false;}
                }
                if(i==layouts.length-1) {
                    svc.onChannelOpened();
                    svc.onMessage(hex("80030a0c"+PROP));await(svc,event(PROP,-1));
                    svc.sent.clear();
                    synchronized(state){state[fan]=0;state[ops]|=bit;live[0]=true;}
                    await(svc,event(PROP,0));
                    set(svc,PROP,2,false);
                    for(int goal:new int[]{1,1,0,0}) set(svc,PROP,goal,true);
                    need(writes[0]==2 && state[fan]==0,"idempotent OFF→ON→OFF→OFF never re-wakes fan");
                    svc.sent.clear();
                    synchronized(state){state[fan]=1;state[ops]&=~bit;}
                    await(svc,event(PROP,1));
                    set(svc,PROP,0,false);
                    need(writes[0]==2,"read-only actuator untouched");
                    svc.sent.clear();
                    synchronized(state){state[fan]=-1;}
                    await(svc,event(PROP,-1));
                    set(svc,PROP,1,false);
                    synchronized(state){state[fan]=8;state[ops]|=bit;state[auto]=-1;}
                    await(svc,event(PROP,1));
                    svc.onMessage(hex("80030a0c"+AUTO));await(svc,event(AUTO,-1));
                    set(svc,AUTO,1,false);
                    need(writes[0]==2 && autoWrites[0]==0,"unknown POWER and AUTO never toggle");
                    synchronized(state){state[auto]=0;}
                    await(svc,event(AUTO,0));
                    set(svc,AUTO,2,false);
                    for(int goal:new int[]{1,1,0,0}) set(svc,AUTO,goal,true);
                    need(autoWrites[0]==2 && state[auto]==0,"idempotent AUTO via compact fan");
                    svc.sent.clear();
                    synchronized(state){state[auto]=1;state[policy]=0;}
                    await(svc,event(AUTO,1));
                    // A live policy change must disable the fan without introducing hidden controls in 0x8007.
                    StringBuilder disabled=new StringBuilder();
                    for(byte b:DanpungCcProto.groupUpdate(spec,0,0)) disabled.append(String.format("%02x",b&255));
                    await(svc,disabled.toString());
                    set(svc,AUTO,0,false);
                    set(svc,PROP,0,false);
                    need(writes[0]==2 && autoWrites[0]==2,"read-only policy prevents both writes");
                    synchronized(state){state[policy]=initial[policy];}
                }
                DanpungCarControl.stop(receiver);
            }
            // An intervening projection can change the car while the former endpoint is gone.
            synchronized(state){state[fan]=0;}
            DanpungCarControl.start(receiver,layouts.length+1,act);
            DanpungCarControl next=(DanpungCarControl)VendorExtensionBase.registered;
            checkService(next,true);
            next.onChannelOpened();next.onMessage(hex("80030a0c"+PROP));await(next,event(PROP,0));
            need(writes[0]==2 && autoWrites[0]==2,"a fresh AA session must not replay the former SET");
            System.out.println("ok   AA fan companions: 7 presets, no PRIMARY widgets, DCL1 op12/19, read-only, unknown, OFF and fresh session");
        } finally {
            DanpungCarControl.stop(receiver);DanpungCarControl.paused(act);SystemProperties.set(DanpungCarControl.KEY,active);
            DanpungCarControl.layoutFile=old;Files.deleteIfExists(layout.toPath());
            AaClimateBridgeFixture.uninstall();VendorExtensionBase.registered=null;
        }
    }
}
