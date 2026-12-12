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
    static int power(byte[] group,int side,int ordinal) {
        need((Integer)one(group,1)==1,"PRIMARY");
        int found=0,flag=-1;int[] count=new int[3];
        for (Object x:fields(group,2)) {
            byte[] ctl=(byte[])x;
            int rail=(Integer)one(ctl,6); ++count[rail];
            byte[] prop=(byte[])one((byte[])one(ctl,1),1);
            if ((Integer)one(prop,1)!=354419984) continue;
            need(Arrays.equals(prop,hex(PROP)) && rail==side && count[rail]==ordinal,"power property/seat/rail/order");
            flag=(Integer)one(ctl,4);found++;
        }
        need(found==(ordinal==0?0:1),"power count");
        return flag;
    }
    static void group(DanpungCarControl s,int flag) throws Exception {
        long deadline=System.nanoTime()+4000000000L;
        do {
            synchronized(s.sent) {
                for (byte[] p:s.sent) if(p.length>=2 && p[0]==(byte)128 && p[1]==7 &&
                        power((byte[])one(Arrays.copyOfRange(p,2,p.length),1),2,1)==flag) return;
            }
            Thread.sleep(10);
        } while(System.nanoTime()<deadline);
        throw new AssertionError("missing 0x8007 power="+flag);
    }
    static String event(int level) {return "80050a0c"+PROP+(level<0?"1802":"1202180"+level+"1801");}
    static void set(DanpungCarControl s,int value) {
        s.onMessage(hex("80010a0c"+PROP+"1202180"+value));
    }
    public static void run(final int[] initial) throws Exception {
        final int fan=DanpungAaClimateClient.FAN, ops=DanpungAaClimateClient.OPERABLE, bit=1<<19;
        final int[] state=initial.clone(), writes={0}; final boolean[] live={false};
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
                        if(op!=0) {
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
                "v2:compact:POWER,SMART_SEAT_DRV:FAN_SPEED","v2:stepper:AC,POWER:-","v2:stepper:AC:-","v2:stepper:POWER:-"};
            int[] sides={2,2,2,2,0,1,1,1,2,1,1,1,2,2,0,2}, places={7,6,8,6,0,6,7,1,2,1,2,2,1,2,0,1};
            for(int i=0;i<layouts.length;i++) {
                Files.write(layout.toPath(),layouts[i].getBytes(StandardCharsets.US_ASCII));
                DanpungCarControl.start(receiver,i+1,act);
                DanpungCarControl svc=(DanpungCarControl)VendorExtensionBase.registered;
                need(svc!=null,"endpoint registered");
                byte[] entry=(byte[])one(hex(svc.getServiceName().substring(6)),1);
                need((Integer)one(entry,1)==13,"channel 13");
                byte[] top=(byte[])one((byte[])one(entry,15),2);
                int flag=power((byte[])one(top,3),sides[i],places[i]);
                if(i==layouts.length-1) {
                    need(flag==0,"no seed must not promise a writable power control");
                    svc.onChannelOpened();
                    synchronized(state){state[fan]=0;state[ops]|=bit;live[0]=true;}
                    group(svc,1);
                    synchronized(state){live[0]=false;}
                    svc.onMessage(hex("80030a0c"+PROP));await(svc,event(-1));group(svc,0);
                    svc.sent.clear();synchronized(state){live[0]=true;}
                    await(svc,event(0));group(svc,1);
                    for(int goal:new int[]{1,1,0,0}) {
                        svc.sent.clear();set(svc,goal);await(svc,"80020a0c"+PROP+"1000");
                    }
                    need(writes[0]==2 && state[fan]==0,"idempotent OFF→ON→OFF→OFF never re-wakes fan");
                    svc.sent.clear();
                    synchronized(state){state[fan]=1;state[ops]&=~bit;}
                    await(svc,event(1));group(svc,0);
                    set(svc,0);await(svc,"80020a0c"+PROP+"10e6ffffffffffffffff01");
                    need(writes[0]==2,"read-only actuator untouched");
                    svc.sent.clear();
                    synchronized(state){state[fan]=-1;}
                    await(svc,event(-1));
                    synchronized(state){state[fan]=8;state[ops]|=bit;}
                    await(svc,event(1));group(svc,1);
                }
                DanpungCarControl.stop(receiver);
            }
            // An intervening projection can change the car while the former endpoint is gone.
            synchronized(state){state[fan]=0;}
            DanpungCarControl.start(receiver,layouts.length+1,act);
            DanpungCarControl next=(DanpungCarControl)VendorExtensionBase.registered;
            byte[] service=(byte[])one(hex(next.getServiceName().substring(6)),1);
            byte[] top=(byte[])one((byte[])one(service,15),2);
            need(power((byte[])one(top,3),2,1)==1,"confirmed OFF enables power in the initial declaration");
            next.onChannelOpened();next.onMessage(hex("80030a0c"+PROP));await(next,event(0));
            need(writes[0]==2,"a fresh AA session must not replay the former SET");
            System.out.println("ok   AA POWER: 7 presets, both rail orders, DCL1 op19, read-only, unknown, OFF and fresh session");
        } finally {
            DanpungCarControl.stop(receiver);DanpungCarControl.paused(act);SystemProperties.set(DanpungCarControl.KEY,active);
            DanpungCarControl.layoutFile=old;Files.deleteIfExists(layout.toPath());
            AaClimateBridgeFixture.uninstall();VendorExtensionBase.registered=null;
        }
    }
}
