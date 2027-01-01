package com.ev6.cpwl;

import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import kr.danpung.DanpungCpRoute;
import kr.danpung.DanpungCpLaneSet;
import kr.danpung.DanpungCpStandard;
import kr.danpung.DanpungCpTurn;
import kr.danpung.DanpungMainOwner;
import kr.danpung.DanpungStandard;

public class RouteSilence {
    enum Mode { Controller, Accessory, NA }
    enum Flag { DISABLE, ENABLE }
    public static class Cluster {
        int meters, clears, trips, failures, lastIcon, motionMeters;
        int mains,huds,lanes,distances,hudClears,laneClears,distanceClears,failHud;
        Runnable afterTrip,afterLane;
        public void updateTBTInfo(int a,int b,float c,float d,int e,int f,int g,int h,int i) {
            if(a==0 && failures>0){failures--;throw new IllegalStateException();}
            mains++;lastIcon=a;meters=(int)d; if(a==0)clears++;
        }
        public void updateTBTSubInfo(float a,int b,int c,int d,int e,int f,int g,float h,int i,int j){
            trips++; if(afterTrip!=null) afterTrip.run();
        }
        public void updateLaneInfo(byte[] b){
            check(b.length==81 && b[0]==(byte)241);lanes++;
            if(b[1]==0){
                for(int i=2;i<81;i++)check(b[i]==0);laneClears++;
                if(afterLane!=null)afterLane.run();
            }
        }
        public void updateTPTurnListNew(byte[] b){
            check(b[0]==(byte)242);
            if(b.length==2 && failHud>0){failHud--;throw new IllegalStateException();}
            huds++;if(b.length==2){check(b[1]==0);hudClears++;}
        }
        public void updateTBTSubInfo2C(int a,int b,int c,int d,int e,int f,int g,int h,int i){
            distances++;
            if (a == 0 && c > 0 && (SystemProperties.getInt("persist.danpung.tunnel", 0) == 1
                    || SystemProperties.getInt("persist.danpung.arrival", 0) == 1)) {
                check(b+d+e+f+g+h+i == 0);
                motionMeters = c;
            } else if (a==0) {check(b+c+d+e+f+g+h+i==0);distanceClears++;}
        }
    }
    public static class RouteState {
        int aR = 1;
        int[] bd = new int[]{0};
        int ba = 350;
        int aX = 1200;
        String bb = "";
        int bc = 0;
    }
    public static class ManeuverState {
        int DM = 1, DR = 0, DS = 0, DU = 0, DK = 0, DO = 0, DQ = 0;
        String DP = "";
    }
    public static class Output {
        public Cluster Ak=new Cluster();
        int mHudType,mHudNext;String mHudRoad;
        private LinkedHashMap<Integer, Object> Al = new LinkedHashMap<Integer, Object>();
        private LinkedHashMap<Integer, LinkedHashMap<Integer, Object>> Am =
                new LinkedHashMap<Integer, LinkedHashMap<Integer, Object>>();
        int aCalls;
        boolean heldLockInA;
        int hudMeters;
        boolean rejectDistance;
        private void sendHudDist(float distance, int unit) {
            if (rejectDistance) throw new IllegalStateException();
            check(unit == 0);
            hudMeters = (int)distance;
            Ak.updateTBTSubInfo2C(hudMeters,0,0,0,0,0,0,0,0);
            DanpungCpTurn.distanceSent(Ak);
        }

        void stockD(Message m) {
            int[] idx = null, ids = null;
            for (int i = 0; i < m.getItemCnt(); i++) {
                Item it = m.getObjItem(i);
                if (it.getItemId() == 0) ids = it.getItemIntArray();
                if (it.getItemId() == 1) idx = it.getItemIntArray();
            }
            if (idx == null || idx.length == 0) return;
            if (ids != null && ids.length > 0) {
                for (int id : ids) {
                    Integer key = Integer.valueOf(id);
                    LinkedHashMap<Integer, Object> inner = Am.get(key);
                    if (inner == null) {
                        inner = new LinkedHashMap<Integer, Object>();
                        Am.put(key, inner);
                    }
                    inner.put(Integer.valueOf(idx[0]), new ManeuverState());
                }
            } else {
                for (Integer key : Am.keySet()) {
                    LinkedHashMap<Integer, Object> inner = Am.get(key);
                    if (inner != null) inner.put(Integer.valueOf(idx[0]), new ManeuverState());
                }
            }
        }

        @SuppressWarnings("unused")
        private void a(Integer compId, Object routeObj) {
            heldLockInA = Thread.holdsLock(DanpungCpTurn.class);
            aCalls++;
            RouteState rs = (RouteState) routeObj;
            Ak.updateTBTInfo(67, 0, 0, rs.ba, 0, 0, 0, 0, 0);
            DanpungCpTurn.sent(this, compId, routeObj, 67, null);
            DanpungProjectionOwner.routeWritten(this);
        }
    }
    public static class Sender {
        public Mode ar=Mode.Controller;
        public Output ah=new Output();
        public Binder ac=new Binder();
    }
    public static class Item {
        int id,type,value;
        int[] intValues;
        long[] longValues;
        byte[] bytes;
        String strValue;
        Item(int id,int type,int value){this.id=id;this.type=type;this.value=value;}
        Item(int id,int type,long value){this.id=id;this.type=type;this.longValues=new long[]{value};}
        Item(int id,byte[] blob){this.id=id;this.type=11;this.bytes=blob;}
        Item(int id,int type,int[] values){this.id=id;this.type=type;this.intValues=values;this.value=values.length>0?values[0]:0;}
        Item(int id,int type,String strValue){this.id=id;this.type=type;this.strValue=strValue;}
        public int getItemId(){return id;}
        public int getItemParamType(){return type;}
        public int[] getItemIntArray(){return intValues!=null?intValues:new int[]{value};}
        public byte[] getItemByteArray(){return bytes;}
        public long[] getItemLongArray(){return longValues;}
        public String[] getItemStringArray(){return strValue==null?null:new String[]{strValue};}
    }
    public static class Message {
        Item[] items;
        Message(){this(1,1,8,1);}
        Message(int target,int id,int type,int v){items=new Item[]{new Item(0,5,target),new Item(id,type,v)};}
        Message(Item... items){this.items=items;}
        Runnable onRead;
        public Message getItemGroup(){
            Runnable hook=onRead;onRead=null;
            if(hook!=null)hook.run();
            return this;
        }
        public int getItemCnt(){return items.length;}
        public Item getObjItem(int i){return items[i];}
    }
    public static class Binder implements com.tcc.iap2.IIap2Service {
        int starts,stops; boolean accept=true,connected=true;Runnable answer;
        public boolean Iap2SvcNowPlayingStart(){return false;}
        public boolean Iap2SvcStartRouteGuidanceUpdate(String[] components,boolean a,boolean b){
            check(components.length==1 && "RouteGuidanceComponent7".equals(components[0]) && a && !b);
            starts++; connected=accept;
            if(accept && answer!=null)q.postDelayed(answer,20);
            return accept;
        }
        public boolean Iap2SvcStopRouteGuidanceUpdate(String[] comps){
            check(comps.length==1 && comps[0].equals("RouteGuidanceComponent7"));
            stops++;connected=false;return true;
        }
    }
    static void check(boolean ok, String label){if(!ok)throw new AssertionError(label);}
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static final Callable<Boolean> ALLOW_EXPIRY = new Callable<Boolean>() {
        public Boolean call() { return Boolean.TRUE; }
    };
    static final Runnable AA_TAKES_OWNER = new Runnable() {
        public void run() { DanpungMainOwner.sent(DanpungMainOwner.AA); }
    };
    static Handler q;
    static Sender s;
    static Cluster c;
    static long ms;
    static void advance(long delta){
        ms+=delta; DanpungProjectionOwner.testMonoNs=ms*1000000L;
        SystemClock.T=ms; q.advance(delta);
    }
    static android.os.Message envelope(){
        android.os.Message e=new android.os.Message();e.when=SystemClock.T;return e;
    }
    static void input(Message m){DanpungProjectionOwner.routeInput(q,s.ah,m,envelope());}
    static void input(){input(new Message());}
    static void write(int m){
        c.updateTBTInfo(67,0,0,m,0,0,0,0,0);
        DanpungCpTurn.sent(s.ah,1,null,67,null);
        DanpungProjectionOwner.routeWritten(s.ah);
    }
    static void begin(){
        OwnerRegressionSuite.reset(false);
        OwnerRegressionSuite.publishSession(OwnerRegressionSuite.A, OwnerRegressionSuite.IDA);
        q=new Handler(); s=new Sender(); c=s.ah.Ak; ms=10000; advance(0);
        String[] components={"RouteGuidanceComponent7"};
        Object t=DanpungProjectionOwner.routeRequest(s,s.ac,components,true,false); check(t!=null);
        components[0]="changed"; check(!DanpungProjectionOwner.routeReply(t,true,false)); advance(1);
        for(int n:new int[]{509,498,486,476}){input();write(n);}
    }
    static void extras(){
        byte[] f1=new byte[81];f1[0]=(byte)241;f1[1]=1;
        byte[] f2={(byte)242,1,3,4};
        c.updateLaneInfo(f1);DanpungCpTurn.extraSent(c,f1);
        c.updateTPTurnListNew(f2);DanpungCpTurn.extraSent(c,f2);
        c.updateTBTSubInfo2C(476,0,0,0,0,0,0,0,0);DanpungCpTurn.distanceSent(c);
        c.updateTBTSubInfo(476f,0,0,0,0,0,0,0f,0,0);DanpungCpTurn.tripSent(s.ah);
    }
    static String[] components(){return new String[]{"RouteGuidanceComponent7"};}
    static boolean stop(){
        Object t=DanpungProjectionOwner.routeStopToken(s,s.ac,components());
        boolean accepted=s.ac.Iap2SvcStopRouteGuidanceUpdate(components());
        boolean retain=DanpungProjectionOwner.routeStopResult(t,accepted);
        if(!retain){
            DanpungProjectionOwner.routeStopped(s);
            if(DanpungCpTurn.release(s.ah)){
                // V039 nS -> sendHudBlank writes the list twice.
                c.updateTBTSubInfo2C(0,0,0,0,0,0,0,0,0);
                byte[] blank=new byte[81];blank[0]=(byte)241;c.updateLaneInfo(blank);
                for(int i=0;i<2;i++)c.updateTPTurnListNew(new byte[]{(byte)242,0});
            }
        }
        return retain;
    }
    static void report(String name,long recovered){
        System.out.println(name+" recovery_ms="+recovered+" starts="+s.ac.starts+" stops="+s.ac.stops+
            " main="+c.mains+" trip="+c.trips+" f1="+c.lanes+" f2="+c.huds+" dist="+c.distances+
            " clears="+c.clears+" lane_clears="+c.laneClears+" hud_clears="+c.hudClears+
            " meters="+c.meters);
    }
    static void stopBoundary(){
        begin();extras();input(new Message(1,1,8,0));check(!stop());
        advance(70000);check(s.ac.starts==0 && c.clears==1);report("phone_end",-1);
        begin();extras();s.ar=Mode.Accessory;check(!stop());advance(70000);check(s.ac.starts==0);
        begin();extras();s.ac.answer=new Runnable() {
            public void run() { check(s.ac.connected);input(new Message(1,10,6,453));write(453);extras(); }
        };
        long base=ms;check(stop());check(stop());advance(249);check(s.ac.starts==0);
        advance(1);check(s.ac.starts==1 && c.meters==476 && c.clears==0);
        advance(20);check(c.meters==453 && c.clears==0 && s.ac.stops==2);
        report("stop_recovered",ms-base);
        // Duplicate Stop after a response never sends a second Start inside 10 s.
        check(stop());advance(250);check(s.ac.starts==1);advance(4750);
        check(c.clears==1 && c.hudClears==1 && c.laneClears==1 && s.ah.mHudType==-1);
        report("stop_budget",-1);
        for(int wrong=0;wrong<7;wrong++){
            begin();extras();check(stop());if(wrong==0)s.ac.accept=false;
            advance(250);
            if(wrong==1)input(new Message(2,1,8,1)); // another component
            if(wrong==2)input(new Message(1,1,10,1)); // wrong type
            if(wrong==3)input(new Message(1,1,8,255)); // invalid state
            if(wrong==4)input(new Message(1,18,1,1)); // only lane metadata
            if(wrong==5)input(new Message(1,200,8,1)); // unknown
            advance(4749);check(c.clears==0);advance(1);advance(360000);
            check(s.ac.starts==1 && c.meters==0 && c.clears==1 && c.hudClears==1 && c.laneClears==1);
            if(wrong==6)report("stop_accepted_no_reply",-1);
        }
        begin();check(stop());advance(249);input();write(476);advance(1);
        check(s.ac.starts==0 && c.clears==0);
        begin();extras();check(stop());advance(249);DanpungCpTurn.guidanceMode(Flag.DISABLE);
        DanpungCpTurn.guidanceMode(Flag.ENABLE);advance(1);advance(5000);
        check(s.ac.starts==0 && c.clears==0 && c.hudClears==0);
        begin();Object old=DanpungProjectionOwner.routeStopToken(s,s.ac,components());
        check(DanpungProjectionOwner.routeStopToken(s,new Binder(),components())==null);
        check(DanpungProjectionOwner.routeStopToken(s,s.ac,new String[]{"other"})==null);
        OwnerRegressionSuite.publishSession(OwnerRegressionSuite.B,OwnerRegressionSuite.IDB);
        check(DanpungProjectionOwner.routeStopResult(old,true));advance(70000);
        check(c.clears==0 && s.ac.starts==0);
        begin();advance(10001);check(!stop());advance(70000);check(s.ac.starts==0 && c.clears==1);
        begin();check(stop());advance(5001);advance(1);check(s.ac.starts==0 && c.clears==1);
        begin();extras();check(stop());advance(249);DanpungMainOwner.sent(DanpungMainOwner.AA);
        advance(1);advance(5000);check(c.clears==0 && s.ac.starts==0 && c.laneClears==0 && c.hudClears==0);
        // Genuine same-distance input, even when a display icon is not yet available.
        begin();for(int i=0;i<8;i++){advance(20000);input(new Message(1,10,6,476));}
        check(s.ac.starts==0 && c.clears==0);
        begin();extras();check(stop());advance(249);input(new Message(1,1,8,0));advance(70000);
        check(s.ac.starts==0 && c.clears==1 && c.laneClears==1 && c.hudClears==1);
        report("phone_end_without_mode_callback",-1);
        begin();check(stop());advance(250);c.afterLane=AA_TAKES_OWNER;
        extras();advance(4750);check(c.laneClears==1 && c.hudClears==0 && c.clears==0);
        begin();extras();check(stop());advance(250);c.failHud=1;advance(4750);advance(1000);
        check(c.hudClears==1 && c.laneClears==1 && c.distanceClears==1 && c.clears==1);
        begin();extras();s.ac.answer=new Runnable() {
            public void run() { input();write(476); }
        };
        base=ms;advance(50000);advance(20);
        check(c.clears==0 && s.ac.starts==1);report("straight_snapshot",ms-base);
        advance(40000);check(c.clears==0);
        begin();extras();advance(50000);advance(10000);
        for(int i=0;i<10;i++)advance(60000);
        check(c.clears==1 && c.trips==2 && c.hudClears==1 && c.laneClears==1 && s.ac.starts==1 && s.ac.stops==0);
        report("silent_no_reply",-1);
    }
    static void beginSubscribedOnly() {
        OwnerRegressionSuite.reset(false);
        DanpungCpTurn.sessionCreated();
        OwnerRegressionSuite.publishSession(OwnerRegressionSuite.A, OwnerRegressionSuite.IDA);
        q = new Handler(); s = new Sender(); c = s.ah.Ak; ms = 10000; advance(0);
        String[] components = {"RouteGuidanceComponent7"};
        Object t = DanpungProjectionOwner.routeRequest(s, s.ac, components, true, false); check(t != null);
        check(!DanpungProjectionOwner.routeReply(t, true, false)); advance(1);
    }
    static void deliverManeuver(Output out, Message m) {
        DanpungCpRoute.maneuver(m);
        DanpungCpTurn.beforeManeuver(out, m);
        out.stockD(m);
        DanpungCpTurn.afterManeuver(out, m);
    }
    static void lateManeuverDetail() {
        Message routeExplicit = new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(10, 6, 350));
        Message routeNoComp = new Message(new Item(1, 8, 1), new Item(10, 6, 420));
        Message manExplicit = new Message(new Item(0, 5, 1), new Item(1, 5, 0));
        Message manNoComp = new Message(new Item(1, 5, 0));

        // 1. Explicit item 0: immediate render, lock-free u.a, one-shot on duplicate.
        beginSubscribedOnly();
        RouteState r1 = new RouteState(); r1.ba = 350;
        s.ah.Al.put(Integer.valueOf(1), r1);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        check(s.ah.aCalls == 0 && c.mains == 0);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 1 && !s.ah.heldLockInA && c.mains == 1 && c.meters == 350);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 1 && c.mains == 1);

        // 2. Omitted item 0 with empty Am: beforeManeuver pre-seeds Am[1].
        beginSubscribedOnly();
        RouteState r2 = new RouteState(); r2.ba = 420; r2.bd = new int[]{2};
        s.ah.Al.put(Integer.valueOf(1), r2);
        DanpungCpTurn.routeUpdated(s.ah, routeNoComp);
        deliverManeuver(s.ah, new Message(new Item(1, 5, 2)));
        check(s.ah.aCalls == 1 && !s.ah.heldLockInA && c.meters == 420
                && s.ah.Am.get(Integer.valueOf(1)) != null
                && s.ah.Am.get(Integer.valueOf(1)).get(Integer.valueOf(2)) != null);

        // 3. Non-current index ignored, then matching index fires.
        beginSubscribedOnly();
        RouteState r3 = new RouteState(); r3.ba = 280;
        s.ah.Al.put(Integer.valueOf(1), r3);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        deliverManeuver(s.ah, new Message(new Item(0, 5, 1), new Item(1, 5, 9)));
        check(s.ah.aCalls == 0 && c.mains == 0);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 1 && c.meters == 280);

        // 4. Wrong compId ignored.
        beginSubscribedOnly();
        RouteState r4 = new RouteState();
        s.ah.Al.put(Integer.valueOf(1), r4);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        deliverManeuver(s.ah, new Message(new Item(0, 5, 2), new Item(1, 5, 0)));
        check(s.ah.aCalls == 0);

        // 5. Post-stop aR==0 and release() ignored (even before any sent()).
        beginSubscribedOnly();
        RouteState r5a = new RouteState();
        s.ah.Al.put(Integer.valueOf(1), r5a);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        r5a.aR = 0;
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0);

        beginSubscribedOnly();
        RouteState r5b = new RouteState();
        s.ah.Al.put(Integer.valueOf(1), r5b);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        DanpungCpTurn.release(s.ah);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0);

        // 6. Stale route, reset(), guidanceMode(DISABLE), sessionCreated(), expireRoute() ignored.
        beginSubscribedOnly();
        RouteState r6a = new RouteState();
        s.ah.Al.put(Integer.valueOf(1), r6a);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        s.ah.Al.put(Integer.valueOf(1), new RouteState());
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0);

        beginSubscribedOnly();
        s.ah.Al.put(Integer.valueOf(1), new RouteState());
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        DanpungCpTurn.reset(s.ah);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0);

        beginSubscribedOnly();
        s.ah.Al.put(Integer.valueOf(1), new RouteState());
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        DanpungCpTurn.guidanceMode(Flag.DISABLE);
        DanpungCpTurn.guidanceMode(Flag.ENABLE);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0);

        beginSubscribedOnly();
        s.ah.Al.put(Integer.valueOf(1), new RouteState());
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        DanpungCpTurn.sessionCreated();
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0);

        beginSubscribedOnly();
        RouteState r6e = new RouteState();
        s.ah.Al.put(Integer.valueOf(1), r6e);
        write(500);
        Object rcpt = DanpungCpTurn.routeReceipt(s.ah); check(rcpt != null);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        check(DanpungCpTurn.expireRoute(s.ah, rcpt, ALLOW_EXPIRY));
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0);

        // 7. Superseded bd[0] index ignored.
        beginSubscribedOnly();
        RouteState r7 = new RouteState();
        s.ah.Al.put(Integer.valueOf(1), r7);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        r7.bd = new int[]{1};
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0);

        // 8. RouteSilence routeInput + routeWritten timer integration (expire and reply-keepalive).
        beginSubscribedOnly();
        RouteState r8a = new RouteState(); r8a.ba = 350;
        input(routeExplicit);
        s.ah.Al.put(Integer.valueOf(1), r8a);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        check(c.mains == 0);
        deliverManeuver(s.ah, manNoComp);
        check(s.ah.aCalls == 1 && c.meters == 350 && c.clears == 0);
        advance(50000); check(s.ac.starts == 1 && c.meters == 350 && c.clears == 0);
        advance(10000); check(c.clears == 1 && c.meters == 0);

        beginSubscribedOnly();
        RouteState r8b = new RouteState(); r8b.ba = 350;
        input(routeExplicit);
        s.ah.Al.put(Integer.valueOf(1), r8b);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        deliverManeuver(s.ah, manExplicit);
        check(c.meters == 350 && c.clears == 0);
        advance(50000); check(s.ac.starts == 1);
        input(); write(320);
        advance(10000); check(c.clears == 0 && c.meters == 320);

        System.out.println("late_maneuver=ok scenarios=8");
    }
    static void lateManeuverStaleTtlAndInitialProbe() {
        final Message routeExplicit = new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(10, 6, 350));
        Message manExplicit = new Message(new Item(0, 5, 1), new Item(1, 5, 0));

        // 1. Just before/at TTL (10,000 ms): renders 350 m once, 0 premature probes.
        beginSubscribedOnly();
        RouteState r1 = new RouteState(); r1.ba = 350;
        input(routeExplicit);
        s.ah.Al.put(Integer.valueOf(1), r1);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        advance(10000);
        check(s.ac.starts == 0);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 1 && c.meters == 350 && s.ac.starts == 0);

        // 2. Just after TTL (10,001 ms): stale 350 m NOT rendered; routeRefresh requests fresh 0x5201.
        beginSubscribedOnly();
        RouteState r2 = new RouteState(); r2.ba = 350;
        s.ac.answer = new Runnable() {
            public void run() {
                input(routeExplicit);
                RouteState fresh = new RouteState(); fresh.ba = 180;
                s.ah.Al.put(Integer.valueOf(1), fresh);
                // Stock u.c finds Am[1][0] already populated by the earlier 0x5202 and renders fresh 180 m.
                check(s.ah.Am.get(Integer.valueOf(1)) != null && s.ah.Am.get(Integer.valueOf(1)).get(Integer.valueOf(0)) != null);
                write(fresh.ba);
                DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
            }
        };
        input(routeExplicit);
        s.ah.Al.put(Integer.valueOf(1), r2);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        advance(10001);
        check(s.ac.starts == 0);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0 && c.mains == 0 && c.meters == 0 && s.ac.starts == 1);
        advance(20);
        check(c.mains == 1 && c.meters == 180);

        // 3. DelayedFirst (120,000 ms silence with written==null): 50s probe fires once without expireRoute;
        //    late 0x5202 at 120s drops stale 350 m and requests fresh route (starts==2).
        beginSubscribedOnly();
        RouteState r3 = new RouteState(); r3.ba = 350;
        input(routeExplicit);
        s.ah.Al.put(Integer.valueOf(1), r3);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        advance(49999);
        check(s.ac.starts == 0 && c.clears == 0);
        advance(1);
        check(s.ac.starts == 1 && c.clears == 0 && c.mains == 0);
        advance(70000);
        check(s.ac.starts == 1 && c.clears == 0);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 0 && c.mains == 0 && c.meters == 0 && s.ac.starts == 2);

        // 4. Re-route reusing the same maneuver index 0 with fresh Item 10 refreshes atMs and renders 220 m.
        beginSubscribedOnly();
        RouteState r4 = new RouteState(); r4.ba = 350;
        Message routeWithDist350 = new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(10, 6, 350));
        Message routeWithDist220 = new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(10, 6, 220));
        input(routeWithDist350);
        s.ah.Al.put(Integer.valueOf(1), r4);
        DanpungCpTurn.routeUpdated(s.ah, routeWithDist350);
        advance(15000);
        input(routeWithDist220);
        r4.ba = 220;
        DanpungCpTurn.routeUpdated(s.ah, routeWithDist220);
        advance(500);
        deliverManeuver(s.ah, manExplicit);
        check(s.ah.aCalls == 1 && c.meters == 220 && s.ac.starts == 0);

        // 5. Session switch / routeStopped / Accessory mode between 0x5201 and 0x5202 blocks stale render.
        for (int kind = 0; kind < 3; kind++) {
            beginSubscribedOnly();
            RouteState r5 = new RouteState(); r5.ba = 350;
            input(routeExplicit);
            s.ah.Al.put(Integer.valueOf(1), r5);
            DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
            if (kind == 0) OwnerRegressionSuite.publishSession(OwnerRegressionSuite.B, OwnerRegressionSuite.IDB);
            else if (kind == 1) DanpungProjectionOwner.routeStopped(s);
            else s.ar = Mode.Accessory;
            deliverManeuver(s.ah, manExplicit);
            check(s.ah.aCalls == 0 && c.mains == 0);
        }

        // 6. guidanceMode(DISABLE) blocks pre-write 50s silence probe.
        beginSubscribedOnly();
        RouteState r6 = new RouteState(); r6.ba = 350;
        input(routeExplicit);
        s.ah.Al.put(Integer.valueOf(1), r6);
        DanpungCpTurn.routeUpdated(s.ah, routeExplicit);
        DanpungCpTurn.guidanceMode(Flag.DISABLE);
        advance(60000);
        check(s.ac.starts == 0 && c.clears == 0);

        System.out.println("late_maneuver_ttl=ok scenarios=6");
    }
    static void reviewCounterexamples() {
        // Replays all 7 Review.java modes + exact boundary when==acceptedUptime + index advance without Item 10 + live out-of-order 0x5202.
        for (int mode = 0; mode <= 6; mode++) {
            beginSubscribedOnly();
            Message route = new Message(new Item(0, 5, 1), new Item(1, 8, 1),
                    new Item(10, 6, 350), new Item(13, 5, 0));
            android.os.Message event = envelope();
            if (mode == 1) event.when -= 500;
            DanpungProjectionOwner.routeInput(q, s.ah, route, event);
            RouteState live = new RouteState();
            s.ah.Al.put(Integer.valueOf(1), live);
            if (mode == 1) {
                // Pre-approval rejection also suppresses direct render via projection().
                check(DanpungCpTurn.projection(s.ah, Integer.valueOf(1), live, 67) == 0);
            }
            DanpungCpTurn.routeUpdated(s.ah, route);
            if (mode >= 2) { advance(50000); advance(70000); }
            if (mode == 3) {
                Message empty = new Message(new Item(0, 5, 1));
                check(DanpungCpTurn.routeSignal(s.ah, empty) == -1);
                input(empty);
                DanpungCpTurn.routeUpdated(s.ah, empty);
            }
            if (mode == 4) deliverManeuver(s.ah, new Message(new Item(0, 5, 1), new Item(1, 5, 1)));
            if (mode >= 5) {
                Message partial = new Message(1, mode == 5 ? 7 : 10, 6, mode == 5 ? 1000 : 150);
                check(DanpungCpTurn.routeSignal(s.ah, partial) == 1);
                input(partial);
                if (mode == 5) live.aX = 1000;
                else live.ba = 150;
                DanpungCpTurn.routeUpdated(s.ah, partial);
            }
            deliverManeuver(s.ah, new Message(new Item(0, 5, 1), new Item(1, 5, 0)));
            int probesAtDetail = s.ac.starts, metersAtDetail = c.meters, replays = s.ah.aCalls;
            advance(50000); advance(10000);
            if (mode == 0) {
                check(replays == 1 && probesAtDetail == 0 && metersAtDetail == 350 && c.meters == 0);
            } else if (mode == 1) {
                check(replays == 0 && probesAtDetail == 0 && s.ac.starts == 0 && metersAtDetail == 0 && c.meters == 0);
            } else if (mode == 2 || mode == 3 || mode == 4 || mode == 5) {
                check(replays == 0 && probesAtDetail == 2 && metersAtDetail == 0 && c.meters == 0);
            } else {
                check(replays == 1 && probesAtDetail == 1 && metersAtDetail == 150 && c.meters == 0);
            }
        }
        // Boundary when == acceptedUptime: rejected from both render and PendingManeuver registration.
        beginSubscribedOnly();
        Message boundaryRoute = new Message(new Item(0, 5, 1), new Item(1, 8, 1),
                new Item(10, 6, 350), new Item(13, 5, 0));
        android.os.Message boundaryEv = envelope();
        boundaryEv.when -= 1; // beginSubscribedOnly did advance(1) after routeReply
        DanpungProjectionOwner.routeInput(q, s.ah, boundaryRoute, boundaryEv);
        RouteState bLive = new RouteState();
        s.ah.Al.put(Integer.valueOf(1), bLive);
        check(DanpungCpTurn.projection(s.ah, Integer.valueOf(1), bLive, 67) == 0);
        DanpungCpTurn.routeUpdated(s.ah, boundaryRoute);
        deliverManeuver(s.ah, new Message(new Item(0, 5, 1), new Item(1, 5, 0)));
        check(s.ah.aCalls == 0 && c.meters == 0 && s.ac.starts == 0);

        // Live out-of-order 0x5202(index=2) while waiting on index=1 leaves index=1 intact.
        beginSubscribedOnly();
        Message rIdx1 = new Message(new Item(0, 5, 1), new Item(1, 8, 1),
                new Item(10, 6, 260), new Item(13, 5, 1));
        input(rIdx1);
        RouteState live1 = new RouteState(); live1.ba = 260; live1.bd = new int[]{1};
        s.ah.Al.put(Integer.valueOf(1), live1);
        DanpungCpTurn.routeUpdated(s.ah, rIdx1);
        deliverManeuver(s.ah, new Message(new Item(0, 5, 1), new Item(1, 5, 2)));
        check(s.ah.aCalls == 0 && c.mains == 0);
        deliverManeuver(s.ah, new Message(new Item(0, 5, 1), new Item(1, 5, 1)));
        check(s.ah.aCalls == 1 && c.meters == 260);

        // Maneuver index advance without Item 10 does not inherit old maneuver's distance.
        beginSubscribedOnly();
        Message r0 = new Message(new Item(0, 5, 1), new Item(1, 8, 1),
                new Item(10, 6, 400), new Item(13, 5, 0));
        input(r0);
        RouteState liveAdv = new RouteState(); liveAdv.ba = 400; liveAdv.bd = new int[]{0};
        s.ah.Al.put(Integer.valueOf(1), liveAdv);
        DanpungCpTurn.routeUpdated(s.ah, r0);
        Message idxOnly = new Message(new Item(0, 5, 1), new Item(13, 5, 1));
        input(idxOnly);
        liveAdv.bd = new int[]{1};
        DanpungCpTurn.routeUpdated(s.ah, idxOnly);
        deliverManeuver(s.ah, new Message(new Item(0, 5, 1), new Item(1, 5, 1)));
        check(s.ah.aCalls == 0 && c.mains == 0);

        System.out.println("review_counterexamples=ok cases=10");
    }
    static void renewedTicketAndCachedManeuverGuard() {
        Message fullRoute = new Message(new Item(0, 5, 1), new Item(1, 8, 1),
                new Item(10, 6, 350), new Item(13, 5, 0));
        Message stateOnly = new Message(new Item(0, 5, 1), new Item(1, 8, 1));
        Message item7Only = new Message(new Item(0, 5, 1), new Item(7, 6, 900));
        Message man0 = new Message(new Item(0, 5, 1), new Item(1, 5, 0));

        // 1. Astra rejected-initial -> state-only 0x5201: 0 stale 350 m render, bounded refresh requested once.
        beginSubscribedOnly();
        android.os.Message preAccept = envelope();
        preAccept.when -= 500;
        DanpungProjectionOwner.routeInput(q, s.ah, fullRoute, preAccept);
        RouteState r1 = new RouteState(); r1.ba = 350;
        s.ah.Al.put(Integer.valueOf(1), r1);
        DanpungCpTurn.routeUpdated(s.ah, fullRoute);
        advance(120000);
        input(stateOnly);
        DanpungCpTurn.routeUpdated(s.ah, stateOnly);
        deliverManeuver(s.ah, man0);
        check(s.ah.aCalls == 0 && c.mains == 0 && c.meters == 0 && s.ac.starts == 1,
                "case1 aCalls=" + s.ah.aCalls + " mains=" + c.mains + " meters=" + c.meters + " starts=" + s.ac.starts);

        // 2. Astra renewed-ticket -> state-only 0x5201: 0 stale 350 m render, bounded refresh requested.
        beginSubscribedOnly();
        input(fullRoute);
        RouteState r2 = new RouteState(); r2.ba = 350;
        s.ah.Al.put(Integer.valueOf(1), r2);
        DanpungCpTurn.routeUpdated(s.ah, fullRoute);
        advance(50000);
        advance(70000);
        int startsBeforeRenew = s.ac.starts;
        Object t2 = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
        check(t2 != null && !DanpungProjectionOwner.routeReply(t2, true, false), "case2 renew reply");
        advance(1);
        input(stateOnly);
        DanpungCpTurn.routeUpdated(s.ah, stateOnly);
        deliverManeuver(s.ah, man0);
        check(s.ah.aCalls == 0 && c.mains == 0 && c.meters == 0 && s.ac.starts == startsBeforeRenew + 1,
                "case2 aCalls=" + s.ah.aCalls + " meters=" + c.meters + " starts=" + s.ac.starts + " before=" + startsBeforeRenew);

        // 3. Carbon ADV-9: cached Am[1][0] + expireRoute at 60s + 120s partial 0x5201 calling u.a() BEFORE routeUpdated().
        beginSubscribedOnly();
        input(fullRoute);
        RouteState r3 = new RouteState(); r3.ba = 350;
        s.ah.Al.put(Integer.valueOf(1), r3);
        DanpungCpTurn.routeUpdated(s.ah, fullRoute);
        deliverManeuver(s.ah, man0);
        check(s.ah.aCalls == 1 && c.meters == 350 && s.ah.Am.get(Integer.valueOf(1)).get(Integer.valueOf(0)) != null, "case3 init");
        advance(50000); advance(10000); // expireRoute clears cluster & LAST_DIST
        check(c.clears == 1 && c.meters == 0, "case3 expire clears=" + c.clears + " meters=" + c.meters);
        advance(60000); // total 120s
        input(item7Only);
        // Stock u.c(item7Only) sees cached Am[1][0] and invokes projection() BEFORE routeUpdated()!
        int proj3 = DanpungCpTurn.projection(s.ah, Integer.valueOf(1), r3, 67);
        check(proj3 == 0, "case3 proj=" + proj3);
        DanpungCpTurn.routeUpdated(s.ah, item7Only);
        check(c.meters == 0 && s.ac.starts == 2, "case3 end meters=" + c.meters + " starts=" + s.ac.starts);

        // 4. Cached maneuver Am[1][1] with bd[0] index advance 0 -> 1 without Item 10 -> projection() returns 0!
        beginSubscribedOnly();
        input(fullRoute);
        RouteState r4 = new RouteState(); r4.ba = 400; r4.bd = new int[]{0};
        s.ah.Al.put(Integer.valueOf(1), r4);
        s.ah.stockD(man0);
        s.ah.stockD(new Message(new Item(0, 5, 1), new Item(1, 5, 1)));
        check(DanpungCpTurn.projection(s.ah, Integer.valueOf(1), r4, 67) == 67, "case4 initial");
        DanpungCpTurn.routeUpdated(s.ah, fullRoute);
        Message idxAdv = new Message(new Item(0, 5, 1), new Item(13, 5, 1));
        input(idxAdv);
        r4.bd = new int[]{1};
        check(DanpungCpTurn.projection(s.ah, Integer.valueOf(1), r4, 67) == 0, "case4 adv");
        DanpungCpTurn.routeUpdated(s.ah, idxAdv);

        // 5. Carbon ADV-10: routeInput null exit removes ROUTE_DISPATCH; beforeManeuver clears stale ROUTE_DISPATCH.
        beginSubscribedOnly();
        input(fullRoute);
        check(DanpungProjectionOwner.routeDispatchMessage(s.ah) == fullRoute, "case5a");
        DanpungProjectionOwner.routeInput(q, s.ah, null, envelope());
        check(DanpungProjectionOwner.routeDispatchMessage(s.ah) == null, "case5b");
        input(fullRoute);
        check(DanpungProjectionOwner.routeDispatchMessage(s.ah) == fullRoute, "case5c");
        DanpungCpTurn.beforeManeuver(s.ah, man0);
        check(DanpungProjectionOwner.routeDispatchMessage(s.ah) == null, "case5d");

        System.out.println("renewed_and_cached_item10=ok cases=5");
    }
    static int cpGuidanceMeters(Object route) {
        try {
            Method m = DanpungCpStandard.class.getDeclaredMethod("guidanceMeters", Object.class);
            m.setAccessible(true);
            return ((Integer) m.invoke(null, route)).intValue();
        } catch (Exception e) {
            throw new AssertionError("guidanceMeters reflect failed: " + e);
        }
    }
    static ManeuverState addLeg(Output out, int compId, int idx, int dm, int meters) {
        Integer cKey = Integer.valueOf(compId);
        LinkedHashMap<Integer, Object> inner = out.Am.get(cKey);
        if (inner == null) {
            inner = new LinkedHashMap<Integer, Object>();
            out.Am.put(cKey, inner);
        }
        ManeuverState m = new ManeuverState();
        m.DK = idx; m.DM = dm; m.DR = 0; m.DS = 0; m.DU = 0;
        m.DO = meters; m.DP = Integer.toString(meters); m.DQ = 2;
        inner.put(Integer.valueOf(idx), m);
        DanpungCpStandard.rawLeg(m, meters);
        return m;
    }
    /** Simulate one table slot being replaced while DiPO draws the same dispatch. */
    static void replaceAfterRead(Output out, int compId, int idx, int reads, Object replacement) {
        LinkedHashMap<Integer,Object> table = new LinkedHashMap<Integer,Object>() {
            int left = reads;
            @Override public Object get(Object key) {
                Object result = super.get(key);
                if (Integer.valueOf(idx).equals(key) && --left == 0) put(idx, replacement);
                return result;
            }
        };
        table.putAll(out.Am.get(compId));
        out.Am.put(compId, table);
    }
    static RouteState anchorIndex0Only(int compId) {
        beginSubscribedOnly();
        kr.danpung.test.RuntimeFixture.resetCpDistances();
        Integer cKey = Integer.valueOf(compId);
        addLeg(s.ah, compId, 0, 2, 49);
        RouteState r = new RouteState();
        r.aR = 1; r.bd = new int[]{0}; r.bb = ""; r.ba = 0; r.aX = 3100;
        s.ah.Al.put(cKey, r);
        Message m0 = new Message(new Item(0, 5, compId), new Item(1, 8, 1), new Item(7, 6, 3100), new Item(13, 5, 0));
        input(m0);
        DanpungCpStandard.routeBegin(r);
        DanpungCpStandard.rawTrip(r, 3100);
        int p0 = DanpungCpTurn.projection(s.ah, cKey, r, 67);
        check(p0 == 67, "anchor-leg0-proj=" + p0);
        int d0 = DanpungCpStandard.prepareDistance(s.ah, cKey, r);
        check(d0 == 49, "anchor-leg0-dist=" + d0);
        int[] f0 = DanpungCpTurn.format(s.ah, cKey, r, p0);
        DanpungCpTurn.sent(s.ah, cKey, r, p0, f0);
        DanpungProjectionOwner.routeWritten(s.ah);
        DanpungCpTurn.routeUpdated(s.ah, m0);
        return r;
    }
    static RouteState anchorIndex0Then3(int compId) {
        Integer cKey = Integer.valueOf(compId);
        RouteState r = anchorIndex0Only(compId);
        advance(200);
        addLeg(s.ah, compId, 3, 2, 49);
        r.bd = new int[]{3}; r.aX = 3080;
        Message m3 = new Message(new Item(0, 5, compId), new Item(1, 8, 1), new Item(7, 6, 3080), new Item(13, 5, 3));
        input(m3);
        DanpungCpStandard.routeBegin(r);
        DanpungCpStandard.rawTrip(r, 3080);
        int p3 = DanpungCpTurn.projection(s.ah, cKey, r, 67);
        check(p3 == 67, "anchor-leg3-proj=" + p3);
        int d3 = DanpungCpStandard.prepareDistance(s.ah, cKey, r);
        check(d3 == 49, "anchor-leg3-dist=" + d3);
        int[] f3 = DanpungCpTurn.format(s.ah, cKey, r, p3);
        DanpungCpTurn.sent(s.ah, cKey, r, p3, f3);
        DanpungProjectionOwner.routeWritten(s.ah);
        DanpungCpTurn.routeUpdated(s.ah, m3);
        return r;
    }
    static void derivedLegNoItem10() {
        Integer comp5 = Integer.valueOf(5);

        // 1. Naver Map CP1 exact sequence (0 -> 0->3 shift without item 10 + 15s 1 Hz updates, 0 refresh spam).
        beginSubscribedOnly();
        kr.danpung.test.RuntimeFixture.resetCpDistances();
        addLeg(s.ah, 5, 0, 2, 49);
        addLeg(s.ah, 5, 1, 2, 21);
        addLeg(s.ah, 5, 2, 2, 135);
        RouteState r1 = new RouteState();
        r1.aR = 1; r1.bd = new int[]{0}; r1.bb = ""; r1.ba = 0; r1.aX = 3100;
        s.ah.Al.put(comp5, r1);
        Message m0 = new Message(new Item(0, 5, 5), new Item(1, 8, 1), new Item(7, 6, 3100), new Item(13, 5, 0));
        input(m0);
        DanpungCpStandard.routeBegin(r1);
        DanpungCpStandard.rawTrip(r1, 3100);
        int proj0 = DanpungCpTurn.projection(s.ah, comp5, r1, 67);
        check(proj0 == 67, "subcase1-leg0-proj=" + proj0);
        int dist0 = DanpungCpStandard.prepareDistance(s.ah, comp5, r1);
        check(dist0 == 49, "subcase1-leg0-dist=" + dist0);
        int[] fmt0 = DanpungCpTurn.format(s.ah, comp5, r1, proj0);
        check(Arrays.equals(fmt0, new int[]{13, 90, 10, 0}), "subcase1-leg0-fmt=" + Arrays.toString(fmt0));
        check(DanpungCpStandard.exactMeters(r1) == -1, "subcase1-leg0-exact=" + DanpungCpStandard.exactMeters(r1));
        DanpungCpTurn.sent(s.ah, comp5, r1, proj0, fmt0);
        DanpungProjectionOwner.routeWritten(s.ah);
        DanpungCpTurn.routeUpdated(s.ah, m0);
        check(s.ac.starts == 0, "subcase1-leg0-starts=" + s.ac.starts);

        advance(500);
        addLeg(s.ah, 5, 3, 2, 49);
        addLeg(s.ah, 5, 4, 2, 21);
        addLeg(s.ah, 5, 5, 2, 135);
        advance(100);
        r1.bd = new int[]{3};
        Message m3 = new Message(new Item(0, 5, 5), new Item(1, 8, 1), new Item(7, 6, 3100), new Item(13, 5, 3));
        input(m3);
        DanpungCpStandard.routeBegin(r1);
        DanpungCpStandard.rawTrip(r1, 3100);
        int proj3 = DanpungCpTurn.projection(s.ah, comp5, r1, 67);
        check(proj3 == 67, "subcase1-shift0to3-proj=" + proj3);
        int dist3 = DanpungCpStandard.prepareDistance(s.ah, comp5, r1);
        check(dist3 == 49, "subcase1-shift0to3-dist=" + dist3);
        int[] fmt3 = DanpungCpTurn.format(s.ah, comp5, r1, proj3);
        check(Arrays.equals(fmt3, new int[]{13, 90, 10, 0}), "subcase1-shift0to3-fmt=" + Arrays.toString(fmt3));
        DanpungCpTurn.sent(s.ah, comp5, r1, proj3, fmt3);
        DanpungProjectionOwner.routeWritten(s.ah);
        DanpungCpTurn.routeUpdated(s.ah, m3);
        check(DanpungCpStandard.exactMeters(r1) == -1 && s.ac.starts == 0,
                "subcase1-shift0to3-starts=" + s.ac.starts);

        for (int sec = 1; sec <= 15; sec++) {
            advance(1000);
            int trip = 3100 - sec * 2;
            int wantDist = 49 - sec * 2;
            r1.aX = trip;
            Message tick = new Message(new Item(0, 5, 5), new Item(1, 8, 1), new Item(7, 6, trip), new Item(13, 5, 3));
            input(tick);
            DanpungCpStandard.routeBegin(r1);
            DanpungCpStandard.rawTrip(r1, trip);
            int p = DanpungCpTurn.projection(s.ah, comp5, r1, 67);
            check(p == 67, "subcase1-1hz-proj sec=" + sec + " p=" + p);
            int d = DanpungCpStandard.prepareDistance(s.ah, comp5, r1);
            check(d == wantDist, "subcase1-1hz-dist sec=" + sec + " d=" + d + " want=" + wantDist);
            check(DanpungCpStandard.exactMeters(r1) == -1, "subcase1-1hz-exact sec=" + sec);
            int[] f = DanpungCpTurn.format(s.ah, comp5, r1, p);
            DanpungCpTurn.sent(s.ah, comp5, r1, p, f);
            DanpungProjectionOwner.routeWritten(s.ah);
            DanpungCpTurn.routeUpdated(s.ah, tick);
            check(s.ac.starts == 0, "subcase1-1hz-starts sec=" + sec + " starts=" + s.ac.starts);
        }

        // 2. Mid-route direct join at index=3 rejected + <=1 refresh across 25s + forward 3->4 recovery.
        beginSubscribedOnly();
        kr.danpung.test.RuntimeFixture.resetCpDistances();
        addLeg(s.ah, 5, 3, 2, 49);
        RouteState r2 = new RouteState();
        r2.aR = 1; r2.bd = new int[]{3}; r2.bb = ""; r2.ba = 0; r2.aX = 3100;
        s.ah.Al.put(comp5, r2);
        for (int sec = 0; sec < 25; sec++) {
            if (sec > 0) advance(1000);
            int trip = 3100 - sec;
            r2.aX = trip;
            Message tick = new Message(new Item(0, 5, 5), new Item(1, 8, 1), new Item(7, 6, trip), new Item(13, 5, 3));
            input(tick);
            DanpungCpStandard.routeBegin(r2);
            DanpungCpStandard.rawTrip(r2, trip);
            int p = DanpungCpTurn.projection(s.ah, comp5, r2, 67);
            check(p == 0, "subcase2-direct-idx3-reject sec=" + sec + " p=" + p);
            DanpungCpTurn.routeUpdated(s.ah, tick);
            check(s.ac.starts <= 1, "subcase2-refresh-cap sec=" + sec + " starts=" + s.ac.starts);
        }
        check(s.ac.starts == 1, "subcase2-exact-one-refresh starts=" + s.ac.starts);
        advance(500);
        addLeg(s.ah, 5, 4, 2, 21);
        advance(100);
        r2.bd = new int[]{4};
        r2.aX = 3075;
        Message m4 = new Message(new Item(0, 5, 5), new Item(1, 8, 1), new Item(7, 6, 3075), new Item(13, 5, 4));
        input(m4);
        DanpungCpStandard.routeBegin(r2);
        DanpungCpStandard.rawTrip(r2, 3075);
        int p4 = DanpungCpTurn.projection(s.ah, comp5, r2, 67);
        check(p4 == 67, "subcase2-forward-3to4-proj=" + p4);
        int d4 = DanpungCpStandard.prepareDistance(s.ah, comp5, r2);
        check(d4 == 21, "subcase2-forward-3to4-dist=" + d4);
        DanpungCpTurn.sent(s.ah, comp5, r2, p4, DanpungCpTurn.format(s.ah, comp5, r2, p4));
        DanpungProjectionOwner.routeWritten(s.ah);
        DanpungCpTurn.routeUpdated(s.ah, m4);
        check(s.ac.starts == 1, "subcase2-forward-3to4-starts=" + s.ac.starts);

        // 3. Fresh item 11 display string without item 10 vs stale route.bb + explicit aR=2 Arrived.
        beginSubscribedOnly();
        kr.danpung.test.RuntimeFixture.resetCpDistances();
        LinkedHashMap<Integer, Object> am3 = new LinkedHashMap<Integer, Object>();
        ManeuverState mDisp = new ManeuverState(); mDisp.DK = 0; mDisp.DM = 2;
        am3.put(Integer.valueOf(0), mDisp);
        s.ah.Am.put(comp5, am3);
        RouteState r3 = new RouteState();
        r3.aR = 1; r3.bd = new int[]{0}; r3.bb = "0.3"; r3.bc = 0; r3.ba = 0; r3.aX = 500;
        s.ah.Al.put(comp5, r3);
        Message msg11 = new Message(new Item(0, 5, 5), new Item(1, 8, 1),
                new Item(11, 10, "0.3"), new Item(12, 8, 0), new Item(13, 5, 0));
        input(msg11);
        DanpungCpStandard.routeBegin(r3);
        int p11 = DanpungCpTurn.projection(s.ah, comp5, r3, 67);
        check(p11 == 67, "subcase3a-fresh-item11-proj=" + p11);
        check(cpGuidanceMeters(r3) == -1, "subcase3a-fresh-item11-guidance=" + cpGuidanceMeters(r3));
        check(DanpungCpStandard.exactMeters(r3) == -1, "subcase3a-fresh-item11-exact=" + DanpungCpStandard.exactMeters(r3));
        DanpungCpTurn.sent(s.ah, comp5, r3, p11, DanpungCpTurn.format(s.ah, comp5, r3, p11));
        DanpungProjectionOwner.routeWritten(s.ah);
        DanpungCpTurn.routeUpdated(s.ah, msg11);
        check(s.ac.starts == 0, "subcase3a-fresh-item11-starts=" + s.ac.starts);

        // Stale leftover route.bb="0.3" when dispatchMsg omits item 11 -> MUST return 0.
        advance(1000);
        Message msgNo11 = new Message(new Item(0, 5, 5), new Item(1, 8, 1), new Item(7, 6, 480), new Item(13, 5, 0));
        input(msgNo11);
        DanpungCpStandard.routeBegin(r3);
        r3.aX = 480;
        DanpungCpStandard.rawTrip(r3, 480);
        int pStaleBb = DanpungCpTurn.projection(s.ah, comp5, r3, 67);
        check(pStaleBb == 0, "subcase3b-stale-bb-proj=" + pStaleBb);
        DanpungCpTurn.routeUpdated(s.ah, msgNo11);

        // Explicit item 1 == 2 (aR == 2 Arrived) without item 10 -> returns arrival icon, starts == 0.
        beginSubscribedOnly();
        kr.danpung.test.RuntimeFixture.resetCpDistances();
        LinkedHashMap<Integer, Object> amArr = new LinkedHashMap<Integer, Object>();
        ManeuverState mArr = new ManeuverState(); mArr.DK = 0; mArr.DM = 12;
        amArr.put(Integer.valueOf(0), mArr);
        s.ah.Am.put(comp5, amArr);
        RouteState rArr = new RouteState();
        rArr.aR = 2; rArr.bd = new int[]{0}; rArr.bb = ""; rArr.ba = 0; rArr.aX = 0;
        s.ah.Al.put(comp5, rArr);
        Message msgArr = new Message(new Item(0, 5, 5), new Item(1, 8, 2), new Item(13, 5, 0));
        input(msgArr);
        DanpungCpStandard.routeBegin(rArr);
        int pArr = DanpungCpTurn.projection(s.ah, comp5, rArr, 0);
        check(pArr == 3, "subcase3c-arrived-proj=" + pArr);
        DanpungCpTurn.sent(s.ah, comp5, rArr, pArr, DanpungCpTurn.format(s.ah, comp5, rArr, pArr));
        DanpungProjectionOwner.routeWritten(s.ah);
        DanpungCpTurn.routeUpdated(s.ah, msgArr);
        check(s.ac.starts == 0, "subcase3c-arrived-starts=" + s.ac.starts);

        // Sticky aR==2 when dispatchMsg omits item 1 -> MUST return 0.
        advance(1000);
        Message msgStickyArr = new Message(new Item(0, 5, 5), new Item(7, 6, 0));
        input(msgStickyArr);
        DanpungCpStandard.routeBegin(rArr);
        int pStickyArr = DanpungCpTurn.projection(s.ah, comp5, rArr, 3);
        check(pStickyArr == 0, "subcase3d-sticky-arrived-proj=" + pStickyArr);
        DanpungCpTurn.routeUpdated(s.ah, msgStickyArr);

        // 4. Stale-anchor isolation for BOTH bd={0} and bd={3} across expireRoute, guidanceMode(DISABLE),
        //    sessionCreated, reset, release, and RouteTicket renewal (1st & 2nd <5000ms partial item 7),
        //    plus valid new 0x5202 + full 0x5201 on renewed RouteTicket (1st-packet render, 0 spurious refresh),
        //    plus pre-approval (event.when <= acceptedUptime) with fresh rawLeg.
        for (int shape = 0; shape < 2; shape++) {
            for (int boundary = 0; boundary < 6; boundary++) {
                RouteState rb = (shape == 0) ? anchorIndex0Only(5) : anchorIndex0Then3(5);
                advance(300); // well within < 5000 ms of old rawLeg!
                if (boundary == 0) {
                    Object rcpt = DanpungCpTurn.routeReceipt(s.ah);
                    check(rcpt != null, "subcase4-expire-rcpt");
                    check(DanpungCpTurn.expireRoute(s.ah, rcpt, ALLOW_EXPIRY), "subcase4-expire-ok");
                } else if (boundary == 1) {
                    DanpungCpTurn.guidanceMode(Flag.DISABLE);
                    DanpungCpTurn.guidanceMode(Flag.ENABLE);
                } else if (boundary == 2) {
                    DanpungCpTurn.sessionCreated();
                } else if (boundary == 3) {
                    DanpungCpTurn.reset(s.ah);
                } else if (boundary == 4) {
                    DanpungCpTurn.release(s.ah);
                } else {
                    Object tNew = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
                    check(tNew != null && !DanpungProjectionOwner.routeReply(tNew, true, false), "subcase4-renew");
                    advance(1);
                }
                for (int attempt = 1; attempt <= 2; attempt++) {
                    if (attempt == 2) advance(200); // still well within < 5000 ms!
                    int trip = 3070 - (attempt - 1) * 2;
                    Message partial = new Message(new Item(0, 5, 5), new Item(7, 6, trip));
                    input(partial);
                    DanpungCpStandard.routeBegin(rb);
                    rb.aX = trip;
                    DanpungCpStandard.rawTrip(rb, trip);
                    int pAfter = DanpungCpTurn.projection(s.ah, comp5, rb, 67);
                    check(pAfter == 0, "subcase4-shape-" + shape + "-boundary-" + boundary
                            + "-attempt-" + attempt + "-stale-proj=" + pAfter);
                    DanpungCpTurn.routeUpdated(s.ah, partial);
                }
            }
        }

        // Valid new 0x5202 + full 0x5201 immediately after RouteTicket renewal must render on 1st packet (starts==0).
        RouteState rRenewValid = anchorIndex0Only(5);
        int startsBeforeValidRenew = s.ac.starts;
        advance(300);
        Object tValid = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
        check(tValid != null && !DanpungProjectionOwner.routeReply(tValid, true, false), "subcase4-valid-renew");
        advance(1);
        addLeg(s.ah, 5, 0, 2, 80);
        rRenewValid.aR = 1; rRenewValid.bd = new int[]{0}; rRenewValid.bb = ""; rRenewValid.ba = 0; rRenewValid.aX = 3100;
        Message mRenewValid = new Message(new Item(0, 5, 5), new Item(1, 8, 1), new Item(7, 6, 3100), new Item(13, 5, 0));
        input(mRenewValid);
        DanpungCpStandard.routeBegin(rRenewValid);
        DanpungCpStandard.rawTrip(rRenewValid, 3100);
        int pRenewValid = DanpungCpTurn.projection(s.ah, comp5, rRenewValid, 67);
        check(pRenewValid == 67, "subcase4-valid-renew-proj=" + pRenewValid);
        int dRenewValid = DanpungCpStandard.prepareDistance(s.ah, comp5, rRenewValid);
        check(dRenewValid == 80, "subcase4-valid-renew-dist=" + dRenewValid);
        DanpungCpTurn.sent(s.ah, comp5, rRenewValid, pRenewValid, DanpungCpTurn.format(s.ah, comp5, rRenewValid, pRenewValid));
        DanpungProjectionOwner.routeWritten(s.ah);
        DanpungCpTurn.routeUpdated(s.ah, mRenewValid);
        check(s.ac.starts == startsBeforeValidRenew,
                "subcase4-valid-renew-starts=" + s.ac.starts + " before=" + startsBeforeValidRenew);

        for (long delta : new long[]{1L, 500L}) {
            beginSubscribedOnly();
            kr.danpung.test.RuntimeFixture.resetCpDistances();
            addLeg(s.ah, 5, 0, 2, 49);
            RouteState rPre = new RouteState();
            rPre.aR = 1; rPre.bd = new int[]{0}; rPre.bb = ""; rPre.ba = 0; rPre.aX = 3100;
            s.ah.Al.put(comp5, rPre);
            Message mPre = new Message(new Item(0, 5, 5), new Item(1, 8, 1), new Item(7, 6, 3100), new Item(13, 5, 0));
            android.os.Message evPre = envelope();
            evPre.when -= delta;
            DanpungProjectionOwner.routeInput(q, s.ah, mPre, evPre);
            DanpungCpStandard.routeBegin(rPre);
            DanpungCpStandard.rawTrip(rPre, 3100);
            int pPre = DanpungCpTurn.projection(s.ah, comp5, rPre, 67);
            check(pPre == 0, "subcase4-preapproval-delta" + delta + "-proj=" + pPre);
            DanpungCpTurn.routeUpdated(s.ah, mPre);
            check(s.ac.starts == 0, "subcase4-preapproval-delta" + delta + "-starts=" + s.ac.starts);
        }

        System.out.println("derived_leg_no_item10=ok cases=4");
    }
    static int lastBar = -1;
    static RouteState initBoundaryRoute(int legMeters) {
        beginSubscribedOnly();
        kr.danpung.test.RuntimeFixture.resetCpDistances();
        lastBar = -1;
        RouteState r = new RouteState();
        r.bb = ""; r.ba = 0; r.bc = 0; r.aR = 1;
        s.ah.Al.put(Integer.valueOf(5), r);
        addLeg(s.ah, 5, 0, 2, legMeters);
        return r;
    }
    static int boundaryTick(RouteState r, int idx, int trip, Item... extra) {
        java.util.ArrayList<Item> all = new java.util.ArrayList<Item>(Arrays.asList(
                new Item(0, 5, 5), new Item(1, 8, 1),
                new Item(7, 6, trip), new Item(13, 5, idx)));
        all.addAll(Arrays.asList(extra));
        Message m = new Message(all.toArray(new Item[0]));
        input(m);
        r.aX = trip;
        r.bd = new int[]{idx};
        DanpungCpStandard.routeBegin(r);
        DanpungCpStandard.rawTrip(r, trip);
        for (Item item : extra) {
            if (item.id == 10 && item.type == 6) {
                r.ba = item.value;
                DanpungCpStandard.rawDistance(r, item.value);
            }
            if (item.id == 11) {
                String[] ss = item.getItemStringArray();
                if (ss != null && ss.length > 0) r.bb = ss[0];
            }
            if (item.id == 12 && item.type == 8) {
                r.bc = item.value;
            }
        }
        int result = -99;
        int icon = DanpungCpTurn.projection(s.ah, Integer.valueOf(5), r, idx == 1 ? 70 : 67);
        if (icon != 0) {
            result = DanpungCpStandard.prepareDistance(s.ah, Integer.valueOf(5), r);
            int[] f = DanpungCpTurn.format(s.ah, Integer.valueOf(5), r, icon);
            lastBar = f != null ? f[2] : -1;
            c.updateTBTInfo(icon, 0, 0, result, 0, 0, 0, 0, 0);
            DanpungCpTurn.sent(s.ah, Integer.valueOf(5), r, icon, f);
            DanpungProjectionOwner.routeWritten(s.ah);
        }
        DanpungCpTurn.routeUpdated(s.ah, m);
        return result;
    }
    static void checkCollect(java.util.List<String> errs, boolean ok, String label) {
        if (!ok) errs.add(label);
    }
    static void failIfErrors(java.util.List<String> errs) {
        if (errs.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < errs.size(); i++) {
            if (i > 0) sb.append("; ");
            sb.append(errs.get(i));
        }
        throw new AssertionError(sb.toString());
    }
    static void nextTurnStaleClear() {
        java.util.ArrayList<String> errs = new java.util.ArrayList<String>();

        // (a) idx=0 Right 49m + prefetched idx=1 Left 21m; advance +5,000 ms to idx=1 (trip=3051) -> Left 21m (icon=70).
        RouteState ra = initBoundaryRoute(49);
        addLeg(s.ah, 5, 1, 1, 21);
        int a0 = boundaryTick(ra, 0, 3100);
        checkCollect(errs, a0 == 49 && c.lastIcon == 67 && c.meters == 49 && c.clears == 0,
                "a-idx0-right49 res=" + a0 + " icon=" + c.lastIcon + " meters=" + c.meters + " clears=" + c.clears);
        advance(5000);
        int a1 = boundaryTick(ra, 1, 3051);
        checkCollect(errs, a1 == 21 && c.lastIcon == 70 && c.meters == 21 && c.clears == 0,
                "a-5000ms-idx1-left21 res=" + a1 + " icon=" + c.lastIcon + " meters=" + c.meters + " clears=" + c.clears);

        // (b) Advance +5,001 ms to idx=1 (trip=3051, no fresh detail) -> projection()==0 AND immediately clears prior Right 49m;
        //     zero opposite-direction retention across 120s of 1 Hz updates; AA-owned main never cleared.
        RouteState rb = initBoundaryRoute(49);
        addLeg(s.ah, 5, 1, 1, 21);
        int b0 = boundaryTick(rb, 0, 3100);
        checkCollect(errs, b0 == 49 && c.lastIcon == 67 && c.meters == 49 && c.clears == 0,
                "b-idx0-right49 res=" + b0 + " icon=" + c.lastIcon + " meters=" + c.meters);
        advance(5001);
        int bMissed = boundaryTick(rb, 1, 3051);
        checkCollect(errs, bMissed == -99 && c.clears >= 1 && c.meters == 0 && c.lastIcon == 0,
                "b-5001ms-stale-next-leg-clear res=" + bMissed + " clears=" + c.clears
                        + " meters=" + c.meters + " icon=" + c.lastIcon);
        int retainedTicks = 0;
        for (int sec = 0; sec < 120; sec++) {
            advance(1000);
            int bt = boundaryTick(rb, 1, 3051);
            if (bt != -99 || c.meters != 0 || c.lastIcon != 0) retainedTicks++;
        }
        checkCollect(errs, retainedTicks == 0 && c.clears >= 1 && c.meters == 0 && c.lastIcon == 0,
                "b-120s-zero-opposite-retention retained=" + retainedTicks + " clears=" + c.clears
                        + " meters=" + c.meters + " icon=" + c.lastIcon);
        RouteState rbAa = initBoundaryRoute(49);
        addLeg(s.ah, 5, 1, 1, 21);
        checkCollect(errs, boundaryTick(rbAa, 0, 3100) == 49, "b-aa-guard-init");
        DanpungMainOwner.sent(DanpungMainOwner.AA);
        advance(5001);
        int bAaMissed = boundaryTick(rbAa, 1, 3051);
        checkCollect(errs, bAaMissed == -99 && c.clears == 0,
                "b-aa-owner-must-not-clear res=" + bAaMissed + " clears=" + c.clears);

        // (c1) At +6,000 ms (after +5,001 ms step to idx=1 at trip=3051, and Boundaries.lost(true, 6000)),
        //      fresh 0x5202 idx=1 Left 21m arrives while stationary (trip=3051) -> Left 21m (icon=70).
        RouteState rc1 = initBoundaryRoute(49);
        addLeg(s.ah, 5, 1, 1, 21);
        checkCollect(errs, boundaryTick(rc1, 0, 3100) == 49, "c1-init");
        advance(5001);
        int c1Missed = boundaryTick(rc1, 1, 3051);
        checkCollect(errs, c1Missed == -99 && c.clears >= 1 && c.meters == 0,
                "c1-5001ms-clear res=" + c1Missed + " clears=" + c.clears + " meters=" + c.meters);
        advance(999);
        addLeg(s.ah, 5, 1, 1, 21);
        int c1Rec = boundaryTick(rc1, 1, 3051);
        checkCollect(errs, c1Rec == 21 && c.lastIcon == 70 && c.meters == 21,
                "c1-6000ms-stationary-fresh-detail res=" + c1Rec + " icon=" + c.lastIcon + " meters=" + c.meters);

        RouteState rc1b = initBoundaryRoute(49);
        addLeg(s.ah, 5, 1, 1, 21);
        checkCollect(errs, boundaryTick(rc1b, 0, 3100) == 49, "c1b-init");
        advance(6000);
        int c1bMissed = boundaryTick(rc1b, 1, 3051);
        checkCollect(errs, c1bMissed == -99 && c.clears >= 1 && c.meters == 0,
                "c1b-6000ms-clear res=" + c1bMissed + " clears=" + c.clears + " meters=" + c.meters);
        addLeg(s.ah, 5, 1, 1, 21);
        int c1bRec = boundaryTick(rc1b, 1, 3051);
        checkCollect(errs, c1bRec == 21 && c.lastIcon == 70 && c.meters == 21,
                "c1b-6000ms-immediate-fresh-detail res=" + c1bRec + " icon=" + c.lastIcon + " meters=" + c.meters);

        // (c2) Moving 1 m/s (Moving.java): after +5,001 ms step to idx=1 at trip=3051, 8x repeated fresh 0x5202 21m
        //      at trip=3050..3043 renders Left 20m..13m (icon=70), never stuck on Right 49m and never resetting back to 21m.
        RouteState rc2 = initBoundaryRoute(49);
        addLeg(s.ah, 5, 1, 1, 21);
        checkCollect(errs, boundaryTick(rc2, 0, 3100) == 49, "c2-init");
        advance(5001);
        int c2Missed = boundaryTick(rc2, 1, 3051);
        checkCollect(errs, c2Missed == -99 && c.clears >= 1 && c.meters == 0,
                "c2-5001ms-clear res=" + c2Missed + " clears=" + c.clears + " meters=" + c.meters);
        StringBuilder moveMismatch = new StringBuilder();
        for (int i = 1; i <= 8; i++) {
            advance(1000);
            addLeg(s.ah, 5, 1, 1, 21);
            int val = boundaryTick(rc2, 1, 3051 - i);
            int want = 21 - i;
            if (val != want || c.lastIcon != 70 || c.meters != want) {
                if (moveMismatch.length() > 0) moveMismatch.append(",");
                moveMismatch.append("i=").append(i).append(":got=").append(val)
                        .append("/want=").append(want).append("/icon=").append(c.lastIcon)
                        .append("/m=").append(c.meters);
            }
        }
        checkCollect(errs, moveMismatch.length() == 0, "c2-moving-1ms-20to13 " + moveMismatch);
        advance(100);
        int c2Exact = boundaryTick(rc2, 1, 3043, new Item(10, 6, 13));
        checkCollect(errs, c2Exact == 13 && c.lastIcon == 70 && c.meters == 13,
                "c2-exact-13 res=" + c2Exact + " icon=" + c.lastIcon + " meters=" + c.meters);

        // (d) Bare item 7-only 1 Hz 0x5201 updates without routeWritten after a valid write must not prevent expiry (<= 60s).
        begin();
        checkCollect(errs, c.meters == 476 && c.clears == 0, "d-init meters=" + c.meters + " clears=" + c.clears);
        for (int sec = 1; sec <= 60; sec++) {
            advance(1000);
            if (c.clears == 0) {
                Message bare = new Message(new Item(0, 5, 1), new Item(7, 6, 3000 - sec));
                input(bare);
                DanpungCpTurn.routeUpdated(s.ah, bare);
            }
        }
        checkCollect(errs, c.clears >= 1 && c.meters == 0,
                "d-bare-item7-must-expire-within-60s clears=" + c.clears + " meters=" + c.meters);

        failIfErrors(errs);
        System.out.println("next_turn_stale_clear=ok cases=5");
    }
    static void subLegAndDisplay() {
        java.util.ArrayList<String> errs = new java.util.ArrayList<String>();

        // (a) Prefetched unused 0x5202, duplicate-before-renew 0x5202, and bound 0x5202 before renewal or guidanceMode(DISABLE->ENABLE):
        //     with 0 0x5202 on the new subscription, BOTH 1st and 2nd 0x5201(idx=0, trip=3075) MUST be rejected.
        String[] typeNames = {"prefetched", "duplicate-before-renew", "bound"};
        String[] boundaryNames = {"renew", "guidance-disable-enable"};
        for (int bIdx = 0; bIdx < 2; bIdx++) {
            for (int type = 0; type < 3; type++) {
                RouteState ra = initBoundaryRoute(49);
                if (type != 0) {
                    int r49 = boundaryTick(ra, 0, 3100);
                    checkCollect(errs, r49 == 49, "a-pre49 " + boundaryNames[bIdx] + "/" + typeNames[type] + "=" + r49);
                    advance(50);
                    int r29 = boundaryTick(ra, 0, 3080);
                    checkCollect(errs, r29 == 29, "a-pre29 " + boundaryNames[bIdx] + "/" + typeNames[type] + "=" + r29);
                }
                if (type == 1) {
                    addLeg(s.ah, 5, 0, 2, 49);
                }
                advance(50);
                if (bIdx == 0) {
                    Object renewed = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
                    checkCollect(errs, renewed != null && !DanpungProjectionOwner.routeReply(renewed, true, false),
                            "a-renew-reply " + typeNames[type]);
                    advance(1);
                } else {
                    DanpungCpTurn.guidanceMode(Flag.DISABLE);
                    DanpungCpTurn.guidanceMode(Flag.ENABLE);
                    advance(1);
                }
                int first = boundaryTick(ra, 0, 3075);
                advance(10);
                int second = boundaryTick(ra, 0, 3075);
                checkCollect(errs, first == -99 && second == -99,
                        "a-isolation " + boundaryNames[bIdx] + "/" + typeNames[type]
                                + " first=" + first + " second=" + second);
            }
        }

        // (b) Mid-leg duplicate 0x5202 (49m) on SAME subscription after progressing 49m -> 29m (trip=3100 -> 3080):
        //     next 0x5201(idx=0, trip=3075) MUST output 24m (keeping initialTrip=3100, never jumping back to 49m).
        RouteState rb = initBoundaryRoute(49);
        checkCollect(errs, boundaryTick(rb, 0, 3100) == 49, "b-init49");
        advance(50);
        checkCollect(errs, boundaryTick(rb, 0, 3080) == 29, "b-progress29");
        advance(50);
        addLeg(s.ah, 5, 0, 2, 49);
        advance(50);
        int b24 = boundaryTick(rb, 0, 3075);
        checkCollect(errs, b24 == 24 && c.meters == 24 && c.lastIcon == 67,
                "b-midleg-dup-keep-24 got=" + b24 + " meters=" + c.meters + " icon=" + c.lastIcon);
        advance(5001);
        int b19 = boundaryTick(rb, 0, 3070);
        checkCollect(errs, b19 == 19 && c.meters == 19 && c.lastIcon == 67,
                "b-same-sub-5001ms-keep-19 got=" + b19 + " meters=" + c.meters);

        // (c) Conflicting duplicate item 10 (Item(10,6,0), Item(10,6,45)) in one 0x5201 -> rejected (projection()==0).
        RouteState rc = initBoundaryRoute(49);
        int dup10 = boundaryTick(rc, 0, 3100, new Item(10, 6, 0), new Item(10, 6, 45));
        checkCollect(errs, dup10 == -99, "c-conflicting-dup-item10-must-reject got=" + dup10);

        // (d) Stale route.bb="900" from 18s-earlier idx=0 when idx=1 sends Item(10,6,45) without item 11,
        //     AND contradictory Item(10,6,45), Item(11,10,"900") without matching item 12 -> prepareDistance()==45 (bar=10),
        //     while consistent Item(10,6,1200), Item(11,10,"1.2"), Item(12,8,0) preserves route.bb (-1).
        RouteState rd1 = initBoundaryRoute(900);
        int d1Init = boundaryTick(rd1, 0, 3100, new Item(10, 6, 900), new Item(11, 10, "900"), new Item(12, 8, 2));
        checkCollect(errs, d1Init == -1 && "900".equals(rd1.bb), "d1-init900 got=" + d1Init + " bb=" + rd1.bb);
        advance(18000);
        addLeg(s.ah, 5, 1, 1, 45);
        int d1Next = boundaryTick(rd1, 1, 2200, new Item(10, 6, 45));
        checkCollect(errs, d1Next == 45 && lastBar == 10 && c.lastIcon == 70,
                "d1-stale-bb-override-45 got=" + d1Next + " bar=" + lastBar + " icon=" + c.lastIcon);

        RouteState rd2 = initBoundaryRoute(49);
        int d2Contra = boundaryTick(rd2, 0, 3100, new Item(10, 6, 45), new Item(11, 10, "900"));
        checkCollect(errs, d2Contra == 45 && lastBar == 10 && c.lastIcon == 67,
                "d2-contradictory-bb-override-45 got=" + d2Contra + " bar=" + lastBar + " icon=" + c.lastIcon);

        RouteState rd3 = initBoundaryRoute(1200);
        int d3Cons = boundaryTick(rd3, 0, 3100, new Item(10, 6, 1200), new Item(11, 10, "1.2"), new Item(12, 8, 0));
        checkCollect(errs, d3Cons == -1 && c.lastIcon == 67 && "1.2".equals(rd3.bb),
                "d3-consistent-1.2km-preserve-bb got=" + d3Cons + " icon=" + c.lastIcon + " bb=" + rd3.bb);

        failIfErrors(errs);
        System.out.println("sub_leg_and_display=ok cases=4");
    }
    public static class SwitchCluster extends Cluster {
        int lastHud = -1;
        @Override public void updateTPTurnListNew(byte[] frame) {
            super.updateTPTurnListNew(frame);
            lastHud = frame.length > 2 ? frame[2] & 255 : 0;
        }
        boolean peer;
        boolean rejectNow;
        int attempts;
        boolean distanceOnce;
        @Override public void updateTBTInfo(int a,int b,float c,float d,int e,int f,int g,int h,int i){
            if(a==0){attempts++; if(rejectNow) throw new IllegalStateException();}
            super.updateTBTInfo(a,b,c,d,e,f,g,h,i);
        }
        @Override public void updateTBTSubInfo2C(int a,int b,int c,int d,int e,int f,int g,int h,int i){
            if(a==0 && distanceOnce){distanceOnce=false; throw new IllegalStateException();}
            super.updateTBTSubInfo2C(a,b,c,d,e,f,g,h,i);
            if(a==0 && peer) DanpungMainOwner.sent(DanpungMainOwner.AA);
        }
    }
    static Method findManeuverInput() {
        try {
            return Class.forName("com.ev6.cpwl.DanpungProjectionOwner").getMethod(
                    "maneuverInput", Handler.class, Object.class, Object.class, android.os.Message.class);
        } catch (Throwable ignored) {
            return null;
        }
    }
    static boolean invokeManeuverInputIfPresent(Handler h, Object out, Object msg, android.os.Message ev) {
        Method mi = findManeuverInput();
        if (mi == null) return false;
        try {
            mi.invoke(null, h, out, msg, ev);
            return true;
        } catch (Throwable e) {
            throw new AssertionError("maneuverInput invoke failed: " + e);
        }
    }
    static void missingDetailTurnClear() {
        java.util.ArrayList<String> errs = new java.util.ArrayList<String>();

        // 1-2. missing(true) & missing(false): idx=0 Right 49m displayed with extras(), then idx=1 + item 10=21
        //      arrives without Am[5][1] (!hasManeuver) for 120 ticks (item 13 repeated vs omitted after n=0).
        //      BOTH must immediately clear stale Right 49m, trigger bounded route refresh once (starts==1),
        //      and not double-clear across subsequent 60s silence.
        for (int mIdx = 0; mIdx < 2; mIdx++) {
            boolean explicit = (mIdx == 0);
            RouteState r = initBoundaryRoute(49);
            checkCollect(errs, boundaryTick(r, 0, 3100) == 49, "missing-init explicit=" + explicit);
            extras();
            for (int n = 0; n <= 120; n++) {
                advance(1000);
                Message m = (n == 0 || explicit)
                        ? new Message(new Item(0, 5, 5), new Item(10, 6, 21), new Item(13, 5, 1))
                        : new Message(new Item(0, 5, 5), new Item(10, 6, 21));
                input(m);
                r.bd = new int[]{1};
                r.ba = 21;
                DanpungCpStandard.routeBegin(r);
                DanpungCpStandard.rawDistance(r, 21);
                // When Am[5][1] is absent, stock u.a returns before projection().
                DanpungCpTurn.routeUpdated(s.ah, m);
                if (n == 0) {
                    boolean receiptNull = DanpungCpTurn.routeReceipt(s.ah) == null;
                    checkCollect(errs,
                            c.lastIcon == 0 && c.meters == 0 && c.clears == 1
                                    && c.hudClears == 1 && c.distanceClears == 1 && receiptNull,
                            "missing-n0 explicit=" + explicit + " icon=" + c.lastIcon
                                    + " meters=" + c.meters + " clears=" + c.clears
                                    + " hud=" + c.hudClears + " dist=" + c.distanceClears
                                    + " receipt=" + (!receiptNull));
                }
            }
            boolean receiptNullAfterLoop = DanpungCpTurn.routeReceipt(s.ah) == null;
            checkCollect(errs,
                    c.lastIcon == 0 && c.meters == 0 && c.clears == 1
                            && c.hudClears == 1 && c.distanceClears == 1
                            && s.ac.starts == 1 && receiptNullAfterLoop,
                    "missing-120s explicit=" + explicit + " icon=" + c.lastIcon
                            + " meters=" + c.meters + " clears=" + c.clears
                            + " hud=" + c.hudClears + " dist=" + c.distanceClears
                            + " probes=" + s.ac.starts + " receipt=" + (!receiptNullAfterLoop));
            advance(50000);
            advance(10000);
            boolean receiptNullAfterSilence = DanpungCpTurn.routeReceipt(s.ah) == null;
            checkCollect(errs,
                    c.lastIcon == 0 && c.meters == 0 && c.clears == 1
                            && c.hudClears == 1 && c.distanceClears == 1 && receiptNullAfterSilence,
                    "missing-silence explicit=" + explicit + " clears=" + c.clears
                            + " hud=" + c.hudClears + " dist=" + c.distanceClears
                            + " receipt=" + (!receiptNullAfterSilence));
        }

        // 3-8. Fault matrix from TurnClear.java: baseline, hud-fail, main-fail, aa-before, aa-between-clears, replace.
        for (String mode : new String[]{"baseline", "hud-fail", "main-fail", "aa-before", "aa-between-clears", "replace"}) {
            RouteState rf = initBoundaryRoute(49);
            SwitchCluster cluster = new SwitchCluster();
            s.ah.Ak = c = cluster;
            addLeg(s.ah, 5, 1, 1, 21);
            checkCollect(errs, boundaryTick(rf, 0, 3100) == 49, "fault-init-" + mode);
            extras();
            advance(5001);
            if ("hud-fail".equals(mode)) c.failHud = 1;
            if ("main-fail".equals(mode)) c.failures = 1;
            if ("aa-before".equals(mode)) DanpungMainOwner.sent(DanpungMainOwner.AA);
            if ("aa-between-clears".equals(mode)) cluster.peer = true;
            if ("replace".equals(mode)) s.ah.Ak = c = new Cluster();
            int missed = boundaryTick(rf, 1, 3051);
            checkCollect(errs, missed == -99, "fault-missed-" + mode + "=" + missed);
            for (int j = 0; j < 60; j++) {
                advance(1000);
                boundaryTick(rf, 1, 3051);
            }
            boolean receiptNull = DanpungCpTurn.routeReceipt(s.ah) == null;
            if ("baseline".equals(mode) || "hud-fail".equals(mode) || "main-fail".equals(mode)) {
                checkCollect(errs,
                        c.lastIcon == 0 && c.meters == 0 && c.clears == 1
                                && c.hudClears == 1 && c.distanceClears == 1 && receiptNull,
                        "fault-" + mode + " icon=" + c.lastIcon + " meters=" + c.meters
                                + " clears=" + c.clears + " hud=" + c.hudClears
                                + " dist=" + c.distanceClears + " receipt=" + (!receiptNull));
            } else if ("aa-before".equals(mode) || "replace".equals(mode)) {
                checkCollect(errs,
                        c.clears == 0 && c.hudClears == 0 && c.distanceClears == 0 && receiptNull,
                        "fault-" + mode + " clears=" + c.clears + " hud=" + c.hudClears
                                + " dist=" + c.distanceClears + " receipt=" + (!receiptNull));
            } else if ("aa-between-clears".equals(mode)) {
                checkCollect(errs,
                        c.distanceClears == 1 && c.hudClears == 0 && c.clears == 0 && receiptNull,
                        "fault-" + mode + " clears=" + c.clears + " hud=" + c.hudClears
                                + " dist=" + c.distanceClears + " receipt=" + (!receiptNull));
            }
        }

        // 9-10. Queued.run(false) & Queued.run(true): rejected oldSnapshot followed by queued oldDetail
        //       must not anchor the renewed subscription (first==-99 && second==-99).
        for (int qIdx = 0; qIdx < 2; qIdx++) {
            boolean delay = (qIdx == 1);
            RouteState rq = initBoundaryRoute(49);
            checkCollect(errs, boundaryTick(rq, 0, 3100) == 49, "queued-init49-" + delay);
            advance(30);
            checkCollect(errs, boundaryTick(rq, 0, 3080) == 29, "queued-step29-" + delay);
            android.os.Message oldEvent = envelope();
            android.os.Message oldDetailEvent = envelope();
            Message oldDetail = new Message(new Item(0, 5, 5), new Item(1, 5, 0));
            Message oldSnapshot = new Message(new Item(0, 5, 5), new Item(1, 8, 1),
                    new Item(7, 6, 3080), new Item(13, 5, 0));
            if (!delay) addLeg(s.ah, 5, 0, 2, 49);
            advance(50);
            Object renewed = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
            checkCollect(errs, renewed != null && !DanpungProjectionOwner.routeReply(renewed, true, false),
                    "queued-renew-" + delay);
            advance(50);
            DanpungProjectionOwner.routeInput(q, s.ah, oldSnapshot, oldEvent);
            boolean rejected = Boolean.FALSE.equals(DanpungProjectionOwner.routeMessageToken(s.ah, oldSnapshot));
            DanpungProjectionOwner.clearRouteMessageToken(s.ah, oldSnapshot);
            if (delay) {
                invokeManeuverInputIfPresent(q, s.ah, oldDetail, oldDetailEvent);
                DanpungCpTurn.beforeManeuver(s.ah, oldDetail);
                addLeg(s.ah, 5, 0, 2, 49);
                DanpungCpTurn.afterManeuver(s.ah, oldDetail);
            }
            int first = boundaryTick(rq, 0, 3075);
            advance(10);
            int second = boundaryTick(rq, 0, 3075);
            checkCollect(errs, rejected && first == -99 && second == -99,
                    "queued-delay=" + delay + " rejected=" + rejected + " first=" + first + " second=" + second);
        }

        failIfErrors(errs);
        System.out.println("missing_detail_turn_clear=ok cases=10");
    }
    static final class DistOut {
        int signal, icon, override, clusterUnit, exact;
        float shown;
    }
    static RouteState initDistanceFixture(boolean wired) {
        if (wired) {
            OwnerRegressionSuite.reset(false);
            DanpungCpTurn.sessionCreated();
            kr.danpung.test.RuntimeFixture.resetCpDistances();
            Bridge.sUsb = true;
            DanpungProjectionOwner.created(OwnerRegressionSuite.cp);
            DanpungProjectionOwner.started(OwnerRegressionSuite.cp, 0);
            OwnerRegressionSuite.dipo.active = true;
            DanpungProjectionOwner.status(OwnerRegressionSuite.cp, 1);
            OwnerRegressionSuite.drain();
            q = new Handler(); s = new Sender(); c = s.ah.Ak; ms = 20000; advance(0);
        } else {
            beginSubscribedOnly();
            kr.danpung.test.RuntimeFixture.resetCpDistances();
            ms = 20000; advance(0);
        }
        RouteState r = new RouteState();
        r.aR = 1; r.bd = new int[]{7}; r.ba = 0; r.aX = 0; r.bb = ""; r.bc = 0;
        s.ah.Al.put(Integer.valueOf(1), r);
        LinkedHashMap<Integer, Object> maneuvers = new LinkedHashMap<Integer, Object>();
        ManeuverState man = new ManeuverState();
        man.DM = 2; man.DR = 0; man.DS = 0; man.DU = 30; man.DK = 7;
        maneuvers.put(Integer.valueOf(7), man);
        s.ah.Am.put(Integer.valueOf(1), maneuvers);
        return r;
    }
    static DistOut distUpdate(RouteState r, int raw, String bb, int bc, boolean wrongType10) {
        return distUpdateEx(r, raw, bb, bc, wrongType10, false);
    }
    static DistOut distUpdateEx(RouteState r, int raw, String bb, int bc, boolean wrongType10, boolean skipExactStore) {
        return distUpdateEx(r, raw, bb, bc, wrongType10, skipExactStore, r.aX > 0);
    }
    static DistOut distUpdateEx(RouteState r, int raw, String bb, int bc, boolean wrongType10,
                                boolean skipExactStore, boolean includeTrip) {
        advance(100);
        java.util.ArrayList<Item> a = new java.util.ArrayList<Item>();
        a.add(new Item(0, 5, 1));
        a.add(new Item(1, 8, r.aR));
        a.add(new Item(13, 5, r.bd[0]));
        if (includeTrip) a.add(new Item(7, 6, r.aX));
        if (wrongType10) {
            a.add(new Item(10, 8, raw));
        } else if (raw >= 0) {
            a.add(new Item(10, 6, raw));
        }
        if (bb != null) a.add(new Item(11, 10, bb));
        if (bc >= 0) a.add(new Item(12, 8, bc));
        Message msg = new Message(a.toArray(new Item[0]));
        input(msg);
        DanpungCpStandard.routeBegin(r);
        if (includeTrip) DanpungCpStandard.rawTrip(r, r.aX);
        if (!wrongType10 && raw >= 0 && !skipExactStore) {
            r.ba = raw;
            DanpungCpStandard.rawDistance(r, raw);
        }
        if (bb != null) r.bb = bb;
        if (bc >= 0) r.bc = bc;
        DistOut out = new DistOut();
        out.signal = DanpungCpTurn.routeSignal(s.ah, msg);
        out.icon = DanpungCpTurn.projection(s.ah, Integer.valueOf(1), r, 67);
        out.override = out.icon == 0 ? -2 : DanpungCpStandard.prepareDistance(s.ah, Integer.valueOf(1), r);
        int unit = out.override >= 0 ? 0
                : r.bc == 0 ? 1 : r.bc == 1 ? 2 : r.bc == 2 ? 0 : r.bc == 3 ? 4 : r.bc == 4 ? 3 : 0;
        if (out.icon == 0) {
            out.shown = -1f;
            out.clusterUnit = -1;
        } else if (out.override >= 0) {
            out.shown = DanpungStandard.shownDistance(out.override, unit);
            out.clusterUnit = DanpungStandard.shownUnit(out.shown, unit);
        } else {
            try {
                out.shown = DanpungStandard.shownDistance(Float.parseFloat(r.bb), unit);
                out.clusterUnit = DanpungStandard.shownUnit(out.shown, unit);
            } catch (Exception badNum) {
                out.shown = -1f;
                out.clusterUnit = -1;
            }
        }
        out.exact = DanpungCpStandard.exactMeters(r);
        DanpungCpTurn.routeUpdated(s.ah, msg);
        return out;
    }
    static void partialDistanceAndUnit() {
        java.util.ArrayList<String> errs = new java.util.ArrayList<String>();

        // 1. bad_exact(45, "0.9", 0) -> override=45, shown=45.0, unit=0;
        //    +100ms same_step_list_only(-1, null, -1) -> keeps override=45, shown=45.0, unit=0 AND exactMeters==-1.
        RouteState r1 = initDistanceFixture(false);
        DistOut d1a = distUpdate(r1, 45, "0.9", 0, false);
        checkCollect(errs, d1a.icon == 67 && d1a.override == 45 && d1a.shown == 45.0f && d1a.clusterUnit == 0,
                "case1-bad_exact icon=" + d1a.icon + " ov=" + d1a.override
                        + " shown=" + d1a.shown + " unit=" + d1a.clusterUnit);
        DistOut d1b = distUpdate(r1, -1, null, -1, false);
        checkCollect(errs,
                d1b.icon == 67 && d1b.override == 45 && d1b.shown == 45.0f && d1b.clusterUnit == 0 && d1b.exact == -1,
                "case1-same_step_list_only icon=" + d1b.icon + " ov=" + d1b.override
                        + " shown=" + d1b.shown + " unit=" + d1b.clusterUnit + " exact=" + d1b.exact);

        // 2. km(1200, "1.2", 0) -> +100ms partial_text_only(-1, "45", -1) -> icon==0.
        RouteState r2 = initDistanceFixture(false);
        DistOut d2a = distUpdate(r2, 1200, "1.2", 0, false);
        checkCollect(errs, d2a.icon == 67 && d2a.override == -1 && d2a.shown == 1.2f && d2a.clusterUnit == 1,
                "case2-km icon=" + d2a.icon + " ov=" + d2a.override + " shown=" + d2a.shown + " unit=" + d2a.clusterUnit);
        DistOut d2b = distUpdate(r2, -1, "45", -1, false);
        checkCollect(errs, d2b.icon == 0,
                "case2-partial_text_only icon=" + d2b.icon + " ov=" + d2b.override
                        + " shown=" + d2b.shown + " unit=" + d2b.clusterUnit);

        // 3. km_prev(1200, "1.2", 0) -> new subscription token -> new_subscription_partial(-1, "45", -1) -> icon==0.
        RouteState r3 = initDistanceFixture(false);
        DistOut d3a = distUpdate(r3, 1200, "1.2", 0, false);
        checkCollect(errs, d3a.icon == 67 && d3a.override == -1 && d3a.shown == 1.2f && d3a.clusterUnit == 1,
                "case3-km_prev icon=" + d3a.icon + " ov=" + d3a.override);
        Object renewed3 = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
        checkCollect(errs, renewed3 != null && !DanpungProjectionOwner.routeReply(renewed3, true, false),
                "case3-renew");
        DistOut d3b = distUpdate(r3, -1, "45", -1, false);
        checkCollect(errs, d3b.icon == 0,
                "case3-new_subscription_partial icon=" + d3b.icon + " ov=" + d3b.override
                        + " shown=" + d3b.shown + " unit=" + d3b.clusterUnit);

        // 4. missing_unit_first(-1, "45", -1) -> icon==0.
        RouteState r4 = initDistanceFixture(false);
        DistOut d4 = distUpdate(r4, -1, "45", -1, false);
        checkCollect(errs, d4.icon == 0,
                "case4-missing_unit_first icon=" + d4.icon + " ov=" + d4.override
                        + " shown=" + d4.shown + " unit=" + d4.clusterUnit);

        // 5. near_zero(45, "0", 0) -> icon==67, override==45, shown==45.0f, clusterUnit==0.
        RouteState r5 = initDistanceFixture(false);
        DistOut d5 = distUpdate(r5, 45, "0", 0, false);
        checkCollect(errs, d5.icon == 67 && d5.override == 45 && d5.shown == 45.0f && d5.clusterUnit == 0,
                "case5-near_zero icon=" + d5.icon + " ov=" + d5.override
                        + " shown=" + d5.shown + " unit=" + d5.clusterUnit);

        // 6. exact_zero(0, "0.1", 0) -> icon==67, override==0, shown==0.0f, clusterUnit==0.
        RouteState r6 = initDistanceFixture(false);
        DistOut d6 = distUpdate(r6, 0, "0.1", 0, false);
        checkCollect(errs, d6.icon == 67 && d6.override == 0 && d6.shown == 0.0f && d6.clusterUnit == 0,
                "case6-exact_zero icon=" + d6.icon + " ov=" + d6.override
                        + " shown=" + d6.shown + " unit=" + d6.clusterUnit);

        // 7. wired_contra(45, "0.9", 0, wired=true) -> icon==67, override==45, shown==45.0f, clusterUnit==0.
        RouteState r7 = initDistanceFixture(true);
        DistOut d7 = distUpdate(r7, 45, "0.9", 0, false);
        checkCollect(errs, d7.icon == 67 && d7.override == 45 && d7.shown == 45.0f && d7.clusterUnit == 0,
                "case7-wired_contra icon=" + d7.icon + " ov=" + d7.override
                        + " shown=" + d7.shown + " unit=" + d7.clusterUnit);

        // 8. m(45, "45", 2) -> +100ms partial_unit_only(-1, null, 0) -> icon==0.
        RouteState r8 = initDistanceFixture(false);
        DistOut d8a = distUpdate(r8, 45, "45", 2, false);
        checkCollect(errs, d8a.icon == 67 && d8a.override == -1 && d8a.shown == 45.0f && d8a.clusterUnit == 0,
                "case8-m icon=" + d8a.icon + " ov=" + d8a.override + " shown=" + d8a.shown + " unit=" + d8a.clusterUnit);
        DistOut d8b = distUpdate(r8, -1, null, 0, false);
        checkCollect(errs, d8b.icon == 0,
                "case8-partial_unit_only icon=" + d8b.icon + " ov=" + d8b.override
                        + " shown=" + d8b.shown + " unit=" + d8b.clusterUnit);

        // 9. bad_previous(1200, "1.2", 0) -> +11000ms wrong_type10(item 10 paramType=8, val=45) -> icon==0.
        RouteState r9 = initDistanceFixture(false);
        DistOut d9a = distUpdate(r9, 1200, "1.2", 0, false);
        checkCollect(errs, d9a.icon == 67 && d9a.override == -1 && d9a.shown == 1.2f && d9a.clusterUnit == 1,
                "case9-bad_previous icon=" + d9a.icon + " ov=" + d9a.override);
        advance(11000);
        DistOut d9b = distUpdate(r9, 45, null, -1, true);
        checkCollect(errs, d9b.icon == 0,
                "case9-wrong_type10 icon=" + d9b.icon + " ov=" + d9b.override
                        + " shown=" + d9b.shown + " unit=" + d9b.clusterUnit);

        // 10-12. Valid mi(1609, "1", 1), yd(91, "100", 3), ft(30, "100", 4) -> icon==67, override==-1.
        RouteState r10 = initDistanceFixture(false);
        DistOut d10 = distUpdate(r10, 1609, "1", 1, false);
        checkCollect(errs, d10.icon == 67 && d10.override == -1 && d10.shown == 1.0f && d10.clusterUnit == 2,
                "case10-mi icon=" + d10.icon + " ov=" + d10.override + " shown=" + d10.shown + " unit=" + d10.clusterUnit);

        RouteState r11 = initDistanceFixture(false);
        DistOut d11 = distUpdate(r11, 91, "100", 3, false);
        checkCollect(errs, d11.icon == 67 && d11.override == -1 && d11.shown == 100.0f && d11.clusterUnit == 4,
                "case11-yd icon=" + d11.icon + " ov=" + d11.override + " shown=" + d11.shown + " unit=" + d11.clusterUnit);

        RouteState r12 = initDistanceFixture(false);
        DistOut d12 = distUpdate(r12, 30, "100", 4, false);
        checkCollect(errs, d12.icon == 67 && d12.override == -1 && d12.shown == 100.0f && d12.clusterUnit == 3,
                "case12-ft icon=" + d12.icon + " ov=" + d12.override + " shown=" + d12.shown + " unit=" + d12.clusterUnit);

        failIfErrors(errs);
        System.out.println("partial_distance_unit=ok cases=12");
    }
    static void monotonicAndInitialExact() {
        java.util.ArrayList<String> errs = new java.util.ArrayList<String>();

        // 1. Full Monotonic matrix (wired=false/true x allExact=false/true):
        //    ds={120, 95, 20, 10}, delays={0, 1900, 5900, 2000} -> ALL 4 MUST output [120, 95, 20, 10].
        int[] ds = {120, 95, 20, 10};
        int[] delays = {0, 1900, 5900, 2000};
        for (int wIdx = 0; wIdx < 2; wIdx++) {
            boolean wired = (wIdx == 1);
            for (int rIdx = 0; rIdx < 2; rIdx++) {
                boolean allExact = (rIdx == 1);
                RouteState r = initDistanceFixture(wired);
                float[] got = new float[4];
                boolean ok = true;
                for (int i = 0; i < 4; i++) {
                    advance(delays[i]);
                    DistOut d = distUpdateEx(r, (allExact || i == 0) ? ds[i] : -1, Integer.toString(ds[i]), 2, false, false);
                    got[i] = d.shown;
                    if (d.icon != 67 || d.shown != (float) ds[i] || d.clusterUnit != 0) ok = false;
                }
                checkCollect(errs, ok,
                        "case1-monotonic wired=" + wired + " allExact=" + allExact + " got=" + Arrays.toString(got));
            }
        }

        // 2. stamp120(120,"120",2) -> +7900ms after8s(-1,"20",2) -> +2000ms after10s1(-1,"10",2).
        RouteState r2 = initDistanceFixture(false);
        DistOut s2a = distUpdateEx(r2, 120, "120", 2, false, false);
        checkCollect(errs, s2a.icon == 67 && s2a.override == -1 && s2a.shown == 120.0f && s2a.clusterUnit == 0,
                "case2-stamp120 icon=" + s2a.icon + " ov=" + s2a.override + " shown=" + s2a.shown);
        advance(7900);
        DistOut s2b = distUpdateEx(r2, -1, "20", 2, false, false);
        checkCollect(errs, s2b.icon == 67 && s2b.override == -1 && s2b.shown == 20.0f && s2b.clusterUnit == 0,
                "case2-after8s icon=" + s2b.icon + " ov=" + s2b.override + " shown=" + s2b.shown);
        advance(2000);
        DistOut s2c = distUpdateEx(r2, -1, "10", 2, false, false);
        checkCollect(errs, s2c.icon == 67 && s2c.override == -1 && s2c.shown == 10.0f && s2c.clusterUnit == 0,
                "case2-after10s1 icon=" + s2c.icon + " ov=" + s2c.override + " shown=" + s2c.shown);

        // 3. anchor120(120,"120",2, aX=2000, rawLeg=120) -> 95 -> 20 -> 10.
        RouteState r3 = initDistanceFixture(false);
        ManeuverState m3 = (ManeuverState) s.ah.Am.get(Integer.valueOf(1)).get(Integer.valueOf(7));
        m3.DO = 120; m3.DQ = 2; m3.DP = "120";
        DanpungCpStandard.rawLeg(m3, 120);
        r3.aX = 2000;
        DistOut a3a = distUpdateEx(r3, 120, "120", 2, false, false);
        checkCollect(errs, a3a.icon == 67 && a3a.shown == 120.0f && a3a.clusterUnit == 0,
                "case3-anchor120 icon=" + a3a.icon + " ov=" + a3a.override + " shown=" + a3a.shown);
        advance(1900); r3.aX = 1975;
        DistOut a3b = distUpdateEx(r3, -1, "95", 2, false, false);
        checkCollect(errs, a3b.icon == 67 && a3b.shown == 95.0f && a3b.clusterUnit == 0,
                "case3-progress25 icon=" + a3b.icon + " ov=" + a3b.override + " shown=" + a3b.shown);
        advance(5900); r3.aX = 1900;
        DistOut a3c = distUpdateEx(r3, -1, "20", 2, false, false);
        checkCollect(errs, a3c.icon == 67 && a3c.shown == 20.0f && a3c.clusterUnit == 0,
                "case3-progress100 icon=" + a3c.icon + " ov=" + a3c.override + " shown=" + a3c.shown);
        advance(2000); r3.aX = 1890;
        DistOut a3d = distUpdateEx(r3, -1, "10", 2, false, false);
        checkCollect(errs, a3d.icon == 67 && a3d.shown == 10.0f && a3d.clusterUnit == 0,
                "case3-progress110 icon=" + a3d.icon + " ov=" + a3d.override + " shown=" + a3d.shown);

        // 4. tripOnly0 (hasRaw=0) vs tripOnly1 (hasRaw=1) -> BOTH produce 120 -> 20 -> 10 (icon==67),
        //    AND genuine subscription renewal purges the old anchor for both.
        for (int hasRaw = 0; hasRaw <= 1; hasRaw++) {
            RouteState r4 = initDistanceFixture(false);
            ManeuverState m4 = (ManeuverState) s.ah.Am.get(Integer.valueOf(1)).remove(Integer.valueOf(7));
            r4.bd = new int[]{0}; m4.DK = 0; m4.DO = 120; m4.DQ = 2; m4.DP = "120";
            s.ah.Am.get(Integer.valueOf(1)).put(Integer.valueOf(0), m4);
            DanpungCpStandard.rawLeg(m4, 120);
            r4.aX = 2000;
            DistOut t0 = distUpdateEx(r4, hasRaw == 0 ? -1 : 120, null, -1, false, false);
            checkCollect(errs, t0.icon == 67 && t0.override == 120 && t0.shown == 120.0f && t0.clusterUnit == 0,
                    "case4-tripOnly" + hasRaw + " icon=" + t0.icon + " ov=" + t0.override + " shown=" + t0.shown);
            advance(7900); r4.aX = 1900;
            DistOut t1 = distUpdateEx(r4, -1, null, -1, false, false);
            checkCollect(errs, t1.icon == 67 && t1.override == 20 && t1.shown == 20.0f && t1.clusterUnit == 0,
                    "case4-tripProgress" + hasRaw + " icon=" + t1.icon + " ov=" + t1.override + " shown=" + t1.shown);
            advance(2000); r4.aX = 1890;
            DistOut t2 = distUpdateEx(r4, -1, null, -1, false, false);
            checkCollect(errs, t2.icon == 67 && t2.override == 10 && t2.shown == 10.0f && t2.clusterUnit == 0,
                    "case4-tripExpired" + hasRaw + " icon=" + t2.icon + " ov=" + t2.override + " shown=" + t2.shown);

            RouteState r4r = initDistanceFixture(false);
            ManeuverState m4r = (ManeuverState) s.ah.Am.get(Integer.valueOf(1)).remove(Integer.valueOf(7));
            r4r.bd = new int[]{0}; m4r.DK = 0; m4r.DO = 120; m4r.DQ = 2; m4r.DP = "120";
            s.ah.Am.get(Integer.valueOf(1)).put(Integer.valueOf(0), m4r);
            DanpungCpStandard.rawLeg(m4r, 120);
            r4r.aX = 2000;
            DistOut tr0 = distUpdateEx(r4r, hasRaw == 0 ? -1 : 120, null, -1, false, false);
            checkCollect(errs, tr0.icon == 67 && tr0.override == 120 && tr0.shown == 120.0f,
                    "case4-renew-init" + hasRaw + " icon=" + tr0.icon + " ov=" + tr0.override);
            advance(300);
            Object renewed4 = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
            checkCollect(errs, renewed4 != null && !DanpungProjectionOwner.routeReply(renewed4, true, false),
                    "case4-renew-reply" + hasRaw);
            r4r.aX = 1980;
            DistOut tr1 = distUpdateEx(r4r, -1, null, -1, false, false);
            checkCollect(errs, tr1.icon == 0,
                    "case4-renew-purge" + hasRaw + " icon=" + tr1.icon + " ov=" + tr1.override + " shown=" + tr1.shown);
        }

        // 5. Explicit arrival (aR=2) beats stale 80m stamp: arrived_zero & arrived_implicit.
        RouteState r5a = initDistanceFixture(false);
        DistOut b5a = distUpdateEx(r5a, 80, "80", 2, false, false);
        checkCollect(errs, b5a.icon == 67 && b5a.override == -1 && b5a.shown == 80.0f,
                "case5-before_arrived icon=" + b5a.icon + " ov=" + b5a.override + " shown=" + b5a.shown);
        advance(4900); r5a.aR = 2;
        DistOut arr0 = distUpdateEx(r5a, -1, "0", 2, false, false);
        checkCollect(errs, arr0.icon == 67 && arr0.shown == 0.0f && arr0.clusterUnit == 0,
                "case5-arrived_zero icon=" + arr0.icon + " ov=" + arr0.override + " shown=" + arr0.shown);

        RouteState r5b = initDistanceFixture(false);
        DistOut b5b = distUpdateEx(r5b, 80, "80", 2, false, false);
        checkCollect(errs, b5b.icon == 67 && b5b.override == -1 && b5b.shown == 80.0f,
                "case5-before_arrived_2 icon=" + b5b.icon + " ov=" + b5b.override + " shown=" + b5b.shown);
        advance(4900); r5b.aR = 2;
        DistOut arrImp = distUpdateEx(r5b, -1, null, -1, false, false);
        checkCollect(errs, arrImp.icon == 67 && arrImp.override == 0 && arrImp.shown == 0.0f && arrImp.clusterUnit == 0,
                "case5-arrived_implicit icon=" + arrImp.icon + " ov=" + arrImp.override + " shown=" + arrImp.shown);

        // 6. P2 bounds: tiny_m_huge_km, tiny_m_huge_mi, oversized, nondecimal, missing_exact_store.
        RouteState r6a = initDistanceFixture(false);
        DistOut d6a = distUpdateEx(r6a, 1, "0.12", 0, false, false);
        checkCollect(errs, d6a.icon == 67 && d6a.override == 1 && d6a.shown == 1.0f && d6a.clusterUnit == 0,
                "case6-tiny_m_huge_km icon=" + d6a.icon + " ov=" + d6a.override
                        + " shown=" + d6a.shown + " unit=" + d6a.clusterUnit);

        RouteState r6b = initDistanceFixture(false);
        DistOut d6b = distUpdateEx(r6b, 2, "0.07", 1, false, false);
        checkCollect(errs, d6b.icon == 67 && d6b.override == 2 && d6b.shown == 2.0f && d6b.clusterUnit == 0,
                "case6-tiny_m_huge_mi icon=" + d6b.icon + " ov=" + d6b.override
                        + " shown=" + d6b.shown + " unit=" + d6b.clusterUnit);

        RouteState r6c = initDistanceFixture(false);
        DistOut d6c = distUpdateEx(r6c, -1, "1e30", 0, false, false);
        checkCollect(errs, d6c.icon == 0,
                "case6-no_exact_oversized icon=" + d6c.icon + " ov=" + d6c.override + " shown=" + d6c.shown);

        RouteState r6d = initDistanceFixture(false);
        DistOut d6d = distUpdateEx(r6d, -1, "0x1p20", 0, false, false);
        checkCollect(errs, d6d.icon == 0,
                "case6-no_exact_nondecimal icon=" + d6d.icon + " ov=" + d6d.override + " shown=" + d6d.shown);

        RouteState r6e = initDistanceFixture(false);
        DistOut d6e = distUpdateEx(r6e, 45, "0.9", 0, false, true);
        checkCollect(errs, d6e.icon == 0,
                "case6-missing_exact_store icon=" + d6e.icon + " ov=" + d6e.override + " shown=" + d6e.shown);

        failIfErrors(errs);
        System.out.println("monotonic_and_initial_exact=ok cases=6");
    }
    static void singlePacketClearAndSameIndex() {
        java.util.ArrayList<String> errs = new java.util.ArrayList<String>();

        // 1-2. singleBadDispatch(false) [fail-main-one-packet] & singleBadDispatch(true) [fail-each-once].
        for (int idx = 0; idx < 2; idx++) {
            boolean independent = (idx == 1);
            String label = independent ? "fail-each-once" : "fail-main-one-packet";
            RouteState r = initBoundaryRoute(49);
            SwitchCluster cluster = new SwitchCluster();
            s.ah.Ak = c = cluster;
            addLeg(s.ah, 5, 1, 1, 21);
            checkCollect(errs, boundaryTick(r, 0, 3100) == 49, label + "-init");
            extras();
            advance(5001);
            if (independent) {
                cluster.distanceOnce = true;
                cluster.failHud = 1;
                cluster.failures = 1;
            } else {
                cluster.rejectNow = true;
            }
            checkCollect(errs, boundaryTick(r, 1, 3051) == -99, label + "-missed");
            int samePacketAttempts = cluster.attempts;
            cluster.rejectNow = false;
            for (int t = 0; t < 120; t++) {
                advance(1000);
                boundaryTick(r, 1, 3051);
            }
            int laterAttempts = cluster.attempts - samePacketAttempts;
            boolean receiptNull = DanpungCpTurn.routeReceipt(s.ah) == null;
            checkCollect(errs,
                    samePacketAttempts == 1 && laterAttempts == 1
                            && c.lastIcon == 0 && c.meters == 0
                            && c.clears == 1 && c.hudClears == 1 && c.distanceClears == 1
                            && receiptNull,
                    label + " samePacketAttempts=" + samePacketAttempts + " laterAttempts=" + laterAttempts
                            + " icon=" + c.lastIcon + " meters=" + c.meters
                            + " clears=" + c.clears + " hud=" + c.hudClears + " dist=" + c.distanceClears
                            + " receipt=" + (!receiptNull));
        }

        // 3. sameIndex() (unsupported-51-oem-0-same-index) + 60s silence without double-clear.
        RouteState r3 = initBoundaryRoute(49);
        checkCollect(errs, boundaryTick(r3, 0, 3100) == 49, "same-index-init");
        extras();
        addLeg(s.ah, 5, 0, 51, 49);
        int nonZeroProj = 0;
        for (int i = 0; i < 120; i++) {
            advance(1000);
            Message m = new Message(new Item(0, 5, 5), new Item(10, 6, 45), new Item(13, 5, 0));
            input(m);
            DanpungCpStandard.routeBegin(r3);
            r3.ba = 45;
            DanpungCpStandard.rawDistance(r3, 45);
            if (DanpungCpTurn.projection(s.ah, Integer.valueOf(5), r3, 0) != 0) nonZeroProj++;
            DanpungCpTurn.routeUpdated(s.ah, m);
        }
        boolean receiptNull3 = DanpungCpTurn.routeReceipt(s.ah) == null;
        checkCollect(errs,
                nonZeroProj == 0 && c.lastIcon == 0 && c.meters == 0
                        && c.clears == 1 && c.hudClears == 1 && c.distanceClears == 1
                        && receiptNull3 && s.ac.starts == 0,
                "same-index-120s nonZero=" + nonZeroProj + " icon=" + c.lastIcon + " meters=" + c.meters
                        + " clears=" + c.clears + " hud=" + c.hudClears + " dist=" + c.distanceClears
                        + " probes=" + s.ac.starts + " receipt=" + (!receiptNull3));
        advance(50000);
        advance(10000);
        boolean receiptNull3Silence = DanpungCpTurn.routeReceipt(s.ah) == null;
        checkCollect(errs,
                c.lastIcon == 0 && c.meters == 0
                        && c.clears == 1 && c.hudClears == 1 && c.distanceClears == 1
                        && receiptNull3Silence,
                "same-index-60s-silence icon=" + c.lastIcon + " meters=" + c.meters
                        + " clears=" + c.clears + " hud=" + c.hudClears + " dist=" + c.distanceClears
                        + " probes=" + s.ac.starts + " receipt=" + (!receiptNull3Silence));

        failIfErrors(errs);
        System.out.println("single_packet_clear_and_same_index=ok cases=3");
    }
    static void maneuverEnvelopeOrder() {
        java.util.ArrayList<String> errs = new java.util.ArrayList<String>();
        Method mi = findManeuverInput();
        checkCollect(errs, mi != null,
                "missing DanpungProjectionOwner.maneuverInput(Handler,Object,Object,Message)");
        for (int pIdx = 0; pIdx < 2; pIdx++) {
            boolean preSnapshot = (pIdx == 1);
            for (int fIdx = 0; fIdx < 2; fIdx++) {
                boolean freshDetail = (fIdx == 1);
                RouteState r = initBoundaryRoute(49);
                checkCollect(errs, boundaryTick(r, 0, 3100) == 49,
                        "order-init49 pre=" + preSnapshot + " fresh=" + freshDetail);
                advance(30);
                checkCollect(errs, boundaryTick(r, 0, 3080) == 29,
                        "order-step29 pre=" + preSnapshot + " fresh=" + freshDetail);
                Message snapshot = new Message(new Item(0, 5, 5), new Item(1, 8, 1),
                        new Item(7, 6, 3080), new Item(13, 5, 0));
                android.os.Message earlier = envelope();
                advance(1);
                android.os.Message detailTime = envelope();
                Message detail = new Message(new Item(0, 5, 5), new Item(1, 5, 0));
                advance(49);
                Object renewed = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
                checkCollect(errs, renewed != null && !DanpungProjectionOwner.routeReply(renewed, true, false),
                        "order-renew pre=" + preSnapshot + " fresh=" + freshDetail);
                long accepted = SystemClock.uptimeMillis();
                advance(20);
                if (preSnapshot) {
                    DanpungProjectionOwner.routeInput(q, s.ah, snapshot, earlier);
                    checkCollect(errs, Boolean.FALSE.equals(DanpungProjectionOwner.routeMessageToken(s.ah, snapshot)),
                            "order-pre-reject pre=" + preSnapshot + " fresh=" + freshDetail);
                    DanpungProjectionOwner.clearRouteMessageToken(s.ah, snapshot);
                }
                if (freshDetail) detailTime = envelope();
                long delta = detailTime.getWhen() - accepted;
                long expectedDelta = freshDetail ? 20L : -49L;
                checkCollect(errs, delta == expectedDelta,
                        "order-delta pre=" + preSnapshot + " fresh=" + freshDetail
                                + " delta=" + delta + " want=" + expectedDelta);
                advance(10);
                if (mi != null) {
                    try {
                        mi.invoke(null, q, s.ah, detail, detailTime);
                    } catch (Throwable e) {
                        errs.add("order-invoke pre=" + preSnapshot + " fresh=" + freshDetail + " err=" + e);
                    }
                }
                DanpungCpTurn.beforeManeuver(s.ah, detail);
                addLeg(s.ah, 5, 0, 2, freshDetail ? 24 : 49);
                DanpungCpTurn.afterManeuver(s.ah, detail);
                advance(10);
                int first = boundaryTick(r, 0, 3075);
                advance(10);
                int second = boundaryTick(r, 0, 3075);
                int want = freshDetail ? 24 : -99;
                checkCollect(errs, first == want && second == want,
                        "order pre=" + preSnapshot + " fresh=" + freshDetail + " delta=" + delta
                                + " want=" + want + " first=" + first + " second=" + second);
            }
        }
        failIfErrors(errs);
        System.out.println("maneuver_envelope_order=ok cases=4");
    }
    static void detailFenceCase(List<String> errors, boolean fresh, boolean withExact, boolean deliver) {
        RouteState r = initBoundaryRoute(49);
        check(boundaryTick(r, 0, 3100) == 49, "detail-fence initial turn");
        advance(30);
        android.os.Message when = envelope();
        int direction = fresh ? 1 : 2;
        int angle = fresh ? -90 : 90;
        Message detail = new Message(new Item(0, 5, 5), new Item(1, 5, 1), new Item(3, 8, direction),
                new Item(5, 6, 24), new Item(6, 10, "24"), new Item(7, 8, 2),
                new Item(8, 8, 0), new Item(9, 8, 0), new Item(11, 1, angle));
        advance(49);
        Object renewed = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
        check(renewed != null && !DanpungProjectionOwner.routeReply(renewed, true, false), "detail-fence renewal");
        long accepted = SystemClock.uptimeMillis();
        advance(20);
        if (fresh) when = envelope();
        boolean approved = false;
        if (deliver) {
            DanpungProjectionOwner.maneuverInput(q, s.ah, detail, when);
            approved = DanpungProjectionOwner.maneuverApproved(s.ah, detail);
            // Mirror the early return only when the source hook contains the rejection branch.
            if (!approved && Boolean.getBoolean("danpung.test.maneuverFence")) {
                DanpungProjectionOwner.clearManeuverMessageToken(s.ah, detail);
            } else {
                DanpungCpTurn.beforeManeuver(s.ah, detail);
                ManeuverState m = addLeg(s.ah, 5, 1, direction, 24);
                m.DU = angle;
                DanpungCpStandard.rawAngle(m, angle);
                DanpungCpTurn.afterManeuver(s.ah, detail);
            }
        }
        advance(10);
        List<Item> items = new ArrayList<Item>(Arrays.asList(new Item(0, 5, 5), new Item(1, 8, 1),
                new Item(7, 6, 3075), new Item(13, 5, 1)));
        if (withExact) items.add(new Item(10, 6, 24));
        Message snapshot = new Message(items.toArray(new Item[0]));
        input(snapshot);
        Object token = DanpungProjectionOwner.routeMessageToken(s.ah, snapshot);
        check(token != null && !Boolean.FALSE.equals(token), "detail-fence post-accept snapshot");
        r.bd = new int[]{1};
        r.aX = 3075;
        r.aR = 1;
        DanpungCpStandard.routeBegin(r);
        DanpungCpStandard.rawTrip(r, r.aX);
        if (withExact) {
            r.ba = 24;
            DanpungCpStandard.rawDistance(r, r.ba);
        }
        ManeuverState stored = (ManeuverState)s.ah.Am.get(5).get(1);
        int icon = 0;
        int meters = -99;
        if (stored != null) {
            icon = DanpungCpTurn.projection(s.ah, 5, r, stored.DM == 1 ? 70 : 67);
            if (icon != 0) {
                meters = DanpungCpStandard.prepareDistance(s.ah, 5, r);
                int[] format = DanpungCpTurn.format(s.ah, 5, r, icon);
                c.updateTBTInfo(icon, 0, 0, meters, 0, 0, 0, 0, 0);
                DanpungCpTurn.sent(s.ah, 5, r, icon, format);
                DanpungProjectionOwner.routeWritten(s.ah);
            }
        }
        DanpungCpTurn.routeUpdated(s.ah, snapshot);
        long delta = when.getWhen() - accepted;
        checkCollect(errors, delta == (fresh ? 20 : -49) && approved == (deliver && fresh)
                        && icon == (fresh ? 70 : 0) && meters == (fresh ? 24 : -99),
                "detailDelivered=" + deliver + " whenDelta=" + delta + " approved=" + approved
                        + " snapshotExact=" + withExact + " selectedIcon=" + icon + " meters=" + meters);
    }

    static void detailFence() {
        List<String> errors = new ArrayList<String>();
        detailFenceCase(errors, false, true, false);
        detailFenceCase(errors, false, false, true);
        detailFenceCase(errors, false, true, true);
        detailFenceCase(errors, true, true, true);
        failIfErrors(errors);
        System.out.println("detail-fence=ok");
    }

    static RouteState startTurnClear(SwitchCluster cluster) {
        RouteState r = initBoundaryRoute(49);
        s.ah.Ak = c = cluster;
        addLeg(s.ah, 5, 1, 1, 21);
        check(boundaryTick(r, 0, 3100) == 49, "turn clear initial turn");
        return r;
    }

    static void resendCase(List<String> errors, Method tick, boolean dropCache, boolean peer)
            throws ReflectiveOperationException {
        SwitchCluster cluster = new SwitchCluster();
        RouteState r = startTurnClear(cluster);
        kr.danpung.DanpungGuide.cpTbtRaw(c, 67, r);
        byte[] frame = {(byte)242, 1, 67, 0, 0, 0, 0, 0, 0, 0, 0};
        DanpungStandard.hudTurnCp(frame);
        c.updateTPTurnListNew(frame);
        DanpungCpTurn.extraSent(c, frame);
        advance(5001);
        check(boundaryTick(r, 1, 3051) == -99 && c.hudClears == 1 && cluster.lastHud == 0,
                "resend initial HUD clear");
        if (dropCache) DanpungStandard.hudTurnCp(new byte[]{(byte)242, 0});
        if (peer) DanpungMainOwner.sent(DanpungMainOwner.AA);
        int before = c.huds;
        for (int sec = 0; sec < 10; sec++) {
            advance(1000);
            tick.invoke(null, SystemClock.elapsedRealtime());
        }
        checkCollect(errors, c.huds == before && cluster.lastHud == 0,
                "resend dropCache=" + dropCache + " peer=" + peer
                        + " hudCommandsAfterClear=" + (c.huds - before) + " lastHud=" + cluster.lastHud);
    }

    static boolean ownerMarkedClear() {
        return SystemProperties.get("sys.danpung.main", "").endsWith(";0");
    }

    static void delayedClear(List<String> errors, int packets, int mode) {
        SwitchCluster cluster = new SwitchCluster();
        RouteState r = startTurnClear(cluster);
        extras();
        advance(5001);
        cluster.rejectNow = true;
        for (int i = 0; i < packets; i++) {
            boundaryTick(r, 1, 3051);
            advance(10);
        }
        int early = cluster.attempts;
        cluster.rejectNow = false;
        if (mode == 1) DanpungMainOwner.sent(DanpungMainOwner.AA);
        if (mode == 2) s.ah.Ak = c = new Cluster();
        for (int i = 0; i < 120; i++) {
            advance(1000);
            boundaryTick(r, 1, 3051);
        }
        int later = cluster.attempts - early;
        boolean marked = ownerMarkedClear();
        boolean receipt = DanpungCpTurn.routeReceipt(s.ah) != null;
        boolean outputs;
        if (mode == 0) {
            outputs = c.clears == 1 && c.hudClears == 1 && c.distanceClears == 1
                    && c.lastIcon == 0 && c.meters == 0;
        } else {
            outputs = c.clears == 0 && (mode != 2 || (c.hudClears == 0 && c.distanceClears == 0));
        }
        checkCollect(errors, early == 1 && later == (mode == 0 ? 1 : 0)
                        && marked == (mode == 0) && !receipt && outputs,
                "burst=" + packets + " mode=" + mode + " early=" + early + " later=" + later
                        + " clears=" + c.clears + "/" + c.hudClears + "/" + c.distanceClears
                        + " icon=" + c.lastIcon + " meters=" + c.meters + " ownerMarkedClear=" + marked
                        + " receipt=" + receipt);
    }

    static void silentClearRetry(List<String> errors) {
        SwitchCluster cluster = new SwitchCluster();
        RouteState r = startTurnClear(cluster);
        extras();
        advance(5001);
        cluster.rejectNow = true;
        check(boundaryTick(r, 1, 3051) == -99 && cluster.attempts == 1 && c.clears == 0,
                "PROBE_B initial main clear failure");
        cluster.rejectNow = false;
        advance(1000);
        boolean marked = ownerMarkedClear();
        boolean receipt = DanpungCpTurn.routeReceipt(s.ah) != null;
        checkCollect(errors, cluster.attempts == 2 && c.clears == 1 && marked && !receipt,
                "PROBE_B packetsAfterFailure=0 attempts=" + cluster.attempts + " clears=" + c.clears
                        + " ownerMarkedClear=" + marked + " receipt=" + receipt);
    }

    static void resendAndBurstClear() {
        List<String> errors = new ArrayList<String>();
        try {
            Method tick = kr.danpung.DanpungResend.class.getDeclaredMethod("tick", long.class);
            tick.setAccessible(true);
            resendCase(errors, tick, false, false);
            resendCase(errors, tick, true, false);
            resendCase(errors, tick, false, true);
        } catch (ReflectiveOperationException exc) {
            throw new IllegalStateException("cannot run DanpungResend.tick", exc);
        }
        delayedClear(errors, 7, 0);
        delayedClear(errors, 8, 0);
        delayedClear(errors, 1, 1);
        delayedClear(errors, 1, 2);
        silentClearRetry(errors);
        failIfErrors(errors);
        System.out.println("resend-and-burst-clear=ok");
    }

    static void journeyCase(List<String> errors, int nextTotal, boolean plusUnit, boolean incremental) {
        RouteState r = initBoundaryRoute(120);
        int first = boundaryTick(r, 0, 150, new Item(10, 6, 120));
        advance(4000);
        int mid = incremental ? boundaryTick(r, 0, 75) : -99;
        advance(4000);
        int next = plusUnit ? boundaryTick(r, 0, nextTotal, new Item(12, 8, 2)) : boundaryTick(r, 0, nextTotal);
        boolean overrun = nextTotal <= 30;
        checkCollect(errors, first == 120 && (!incremental || mid == 45) && next == (overrun ? -99 : 20)
                        && c.meters == (overrun ? 0 : 20) && c.clears == (overrun ? 1 : 0),
                "journey total=" + nextTotal + " plusUnit=" + plusUnit + " incremental=" + incremental
                        + " first=" + first + " mid=" + mid + " next=" + next + " last=" + c.meters
                        + " clears=" + c.clears);
    }

    static void expectDistance(List<String> errors, String label, DistOut out, int icon, Integer override, float shown) {
        checkCollect(errors, out.icon == icon && (icon == 0 || (out.shown == shown
                        && (override == null || out.override == override.intValue()))),
                label + " icon=" + out.icon + " override=" + out.override + " shown=" + out.shown);
    }

    static void extraTrip(List<String> errors, int trip, String display, int unit, String label, String followup) {
        RouteState r = initDistanceFixture(false);
        s.ah.Am.get(1).remove(7);
        r.bd[0] = 0;
        ManeuverState leg = addLeg(s.ah, 1, 0, 2, 120);
        leg.DU = 30;
        r.aX = 150;
        expectDistance(errors, label + " first", distUpdate(r, 120, "120", 2, false), 67, null, 120);
        advance(7900);
        r.aX = trip;
        DistOut out = distUpdate(r, -1, display, unit, false);
        // A complete matching display pair may be used directly or via the derived 20 m.
        Integer override = display != null && unit >= 0 ? null : Integer.valueOf(20);
        expectDistance(errors, label, out, trip <= 30 ? 0 : 67, override, 20);
        if (followup != null) {
            boolean badPair = followup.equals("skiptrip_bad_pair");
            // r.aX stays at 50 m, but this packet omits item 7 and the rawTrip store.
            DistOut later = distUpdateEx(r, -1, badPair ? "200" : null, badPair ? 2 : -1, false, false, false);
            expectDistance(errors, followup, later, badPair ? 0 : 67, null, 20);
        }
    }

    static void journeyAndExtraDistance() {
        List<String> errors = new ArrayList<String>();
        journeyCase(errors, 50, false, false);
        journeyCase(errors, 50, true, false);
        journeyCase(errors, 30, false, false);
        journeyCase(errors, 20, false, false);
        journeyCase(errors, 20, false, true);

        RouteState r = initDistanceFixture(false);
        expectDistance(errors, "same_bad_exact", distUpdate(r, 45, "0.9", 0, false), 67, 45, 45);
        expectDistance(errors, "repeated_bad_11_12", distUpdate(r, -1, "0.9", 0, false), 0, null, 0);
        for (int i = 0; i < 2; i++) {
            r = initDistanceFixture(false);
            expectDistance(errors, "on_arrival_before", distUpdate(r, 80, "80", 2, false), 67, null, 80);
            r.aR = 2;
            if (i == 0) {
                expectDistance(errors, "arrive_partial11", distUpdate(r, -1, "0", -1, false), 67, 0, 0);
            } else {
                expectDistance(errors, "arrive_stale10", distUpdate(r, 80, "0", 2, false), 67, null, 0);
            }
        }
        r = initDistanceFixture(false);
        expectDistance(errors, "full_pair0", distUpdate(r, 120, "120", 2, false), 67, null, 120);
        expectDistance(errors, "display_new", distUpdate(r, -1, "100", 2, false), 67, null, 100);
        expectDistance(errors, "list_after_pair", distUpdate(r, -1, null, -1, false), 67, null, 100);
        extraTrip(errors, 30, null, -1, "trip_at_turn", null);
        extraTrip(errors, 20, null, -1, "trip_beyond_turn", null);
        extraTrip(errors, 50, null, 2, "trip_missing11_but_unit", null);
        extraTrip(errors, 50, "20", -1, "trip_valid_display_no_unit", null);
        extraTrip(errors, 50, "20", 2, "trip_valid", "skiptrip_after_derived");
        extraTrip(errors, 50, "20", 2, "trip_explicit_label", "skiptrip_bad_pair");
        extraTrip(errors, 50, null, -1, "trip_progress_nolabel", null);
        failIfErrors(errors);
        System.out.println("journey-and-extra-distance=ok");
    }

    // 0x5202 Handler and the OEM writes for one component. Keep the parsed objects
    // in Am so a subscription change cannot silently replace them in the fixture.
    static void approvedDetail(int index, int type, int meters) {
        int angle = type == 1 ? -90 : 90;
        Message msg = new Message(new Item(0, 5, 1), new Item(1, 5, index), new Item(3, 8, type),
                new Item(5, 6, meters), new Item(6, 10, String.valueOf(meters)), new Item(7, 8, 2),
                new Item(8, 8, 0), new Item(9, 8, 0), new Item(11, 1, angle));
        DanpungCpRoute.maneuver(msg);
        DanpungProjectionOwner.maneuverInput(q, s.ah, msg, envelope());
        check(DanpungProjectionOwner.maneuverApproved(s.ah, msg), "0x5202 setup rejected index=" + index);
        DanpungCpTurn.beforeManeuver(s.ah, msg);
        ManeuverState m = addLeg(s.ah, 1, index, type, meters);
        m.DU = angle;
        DanpungCpStandard.rawAngle(m, angle);
        DanpungCpTurn.afterManeuver(s.ah, msg);
    }

    // The OEM parser changes bd only for a present item 13. If the selected
    // detail is missing it returns before projection, but routeUpdated still runs.
    static int parseRouteSnapshot(RouteState r, Message msg) {
        return parseRouteSnapshot(r, msg, false);
    }

    static int parseRouteSnapshot(RouteState r, Message msg, boolean deliverLanes) {
        DanpungCpStandard.routeBegin(r);
        for (Item item : msg.items) {
            switch (item.id) {
                case 1: r.aR = item.value; break;
                case 7:
                    r.aX = item.value;
                    DanpungCpStandard.rawTrip(r, r.aX);
                    break;
                case 10:
                    r.ba = item.value;
                    DanpungCpStandard.rawDistance(r, r.ba);
                    break;
                case 13: r.bd = item.getItemIntArray().clone(); break;
                default: break;
            }
        }
        ManeuverState m = (ManeuverState)s.ah.Am.get(1).get(r.bd[0]);
        int icon = 0;
        if (m != null) {
            int oemIcon = m.DM == 2 ? 67 : m.DM == 1 ? 70 : 0;
            icon = DanpungCpTurn.projection(s.ah, 1, r, oemIcon);
            if (icon != 0) {
                int meters = DanpungCpStandard.prepareDistance(s.ah, 1, r);
                boolean tunnel = SystemProperties.getInt("persist.danpung.tunnel", 0) == 1;
                if (tunnel) kr.danpung.DanpungGuide.cpTbtRaw(c, icon, r);
                int corrected = DanpungCpTurn.tunnelDistance(s.ah, 1, r, 0, 0);
                if (corrected > 0) meters = corrected;
                int[] format = DanpungCpTurn.format(s.ah, 1, r, icon);
                c.updateTBTInfo(icon, 0, 0, meters, 0, 0, 0, 0, 0);
                DanpungCpTurn.sent(s.ah, 1, r, icon, format);
                DanpungProjectionOwner.routeWritten(s.ah);
                if (tunnel) DanpungCpTurn.distanceSent(c);
            }
        }
        if (deliverLanes) DanpungCpLaneSet.route(s.ah, msg);
        DanpungCpTurn.routeUpdated(s.ah, msg);
        return icon;
    }

    static int approvedSnapshot(RouteState r, Message msg) {
        input(msg);
        check(!Boolean.FALSE.equals(DanpungProjectionOwner.routeMessageToken(s.ah, msg)), "0x5201 setup rejected");
        return parseRouteSnapshot(r, msg);
    }

    static Message indexedSnapshot(int state, int index, int meters) {
        return new Message(new Item(0, 5, 1), new Item(1, 8, state), new Item(13, 5, index),
                new Item(10, 6, meters));
    }

    static RouteState startHeldTurn() {
        RouteState r = initDistanceFixture(false);
        approvedDetail(0, 2, 49);
        Message initial = new Message(new Item(1, 8, 1), new Item(13, 5, 0), new Item(7, 6, 3100));
        check(approvedSnapshot(r, initial) == 67 && c.meters == 49, "initial derived turn");
        Message roundedTrip = new Message(new Item(1, 8, 1), new Item(7, 6, 3000));
        check(!DanpungCpTurn.routeKeepalive(s.ah, roundedTrip), "omitted distance before hold");
        check(approvedSnapshot(r, roundedTrip) == 0 && c.clears == 0 && c.lastIcon == 67,
                "trip jump holds the shown turn");
        return r;
    }

    static void heldTurnWatchdog() {
        final RouteState r = startHeldTurn();
        check(!DanpungProjectionOwner.routeTokenValid(s.ah,Long.valueOf(DanpungProjectionOwner.current.generation)),
                "wireless subscription admitted a wired token with the same generation");
        final Message explicit = new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(7, 6, 3000));
        final Message tripOnly = new Message(new Item(0, 5, 1), new Item(7, 6, 3000));
        Message foreign=new Message(new Item(0,5,2),new Item(1,8,1),new Item(7,6,3000));
        check(!DanpungCpTurn.routeKeepalive(s.ah,foreign),"different component kept a held turn alive");
        for (Message invalid : new Message[]{
                new Message(new Item(1, 8, 1), new Item(10, 8, 0)),
                new Message(new Item(7, 6, 3000), new Item(1, 8, 2)),
                new Message(new Item(7, 6, 3000), new Item(1, 10, 1)),
                new Message(new Item(13, 5, 0)), new Message(new Item(7, 8, 0)),
                new Message(new Item(1, 8, 1), new Item(13, 5, 1))}) {
            check(!DanpungCpTurn.routeKeepalive(s.ah, invalid), "invalid held-turn reply");
        }
        r.aR = 3;
        check(!DanpungCpTurn.routeKeepalive(s.ah, tripOnly), "inactive stored route");
        r.aR = 1;
        ManeuverState turn = (ManeuverState)s.ah.Am.get(1).remove(0);
        check(!DanpungCpTurn.routeKeepalive(s.ah, explicit), "missing maneuver");
        s.ah.Am.get(1).put(0, new ManeuverState());
        check(!DanpungCpTurn.routeKeepalive(s.ah, explicit), "replaced maneuver");
        s.ah.Am.get(1).put(0, turn);
        turn.DM = 1;
        check(!DanpungCpTurn.routeKeepalive(s.ah, explicit), "changed maneuver type");
        turn.DM = 2;
        check(DanpungCpTurn.routeKeepalive(s.ah, explicit), "active reply for restored held turn");
        final int setupStarts = s.ac.starts;
        s.ac.answer = new Runnable() {
            public void run() {
                Message reply = s.ac.starts == setupStarts + 1 ? explicit : tripOnly;
                check(approvedSnapshot(r, reply) == 0, "held reply must not write distance");
            }
        };
        int writes = c.mains;
        for (int probe = 1; probe <= 2; probe++) {
            advance(50000);
            check(s.ac.starts == setupStarts + probe && c.mains == writes,
                    "held probe " + probe + ": starts=" + s.ac.starts + " writes=" + c.mains + "/" + writes);
            advance(20);  // iPhone response through the normal handler
        }
        advance(19960);
        check(c.lastIcon == 67 && c.mains == writes, "held turn alive at 120 s");
        for (int sec = 130; sec <= 180; sec += 10) {
            advance(10000);
            check(DanpungCpTurn.routeKeepalive(s.ah, tripOnly), "hold inclusive at " + sec + " s");
            check(approvedSnapshot(r, tripOnly) == 0 && c.mains == writes, "held until cap");
        }
        advance(1);
        check(!DanpungCpTurn.routeKeepalive(s.ah, explicit), "hold age > 180 s");
        approvedSnapshot(r, explicit);
        check(c.clears == 1 && c.lastIcon == 0, "first reply after cap clears turn");

        startHeldTurn();
        int priorStarts = s.ac.starts;
        advance(49999);
        check(s.ac.starts == priorStarts && c.clears == 0, "before silence probe");
        advance(1);
        check(s.ac.starts == priorStarts + 1 && c.clears == 0, "50 s silence probe");
        advance(9999);
        check(c.clears == 0, "probe grace period");
        advance(1);
        check(s.ac.starts == priorStarts + 1 && c.clears == 1 && c.lastIcon == 0, "60 s silent expiry");
        System.out.println("held-turn-watchdog=ok");
    }

    static void renewSubscription() {
        Object next = DanpungProjectionOwner.routeRequest(s, s.ac, components(), true, false);
        check(next != null && !DanpungProjectionOwner.routeReply(next, true, false)
                && DanpungProjectionOwner.routeToken(s.ah) == next, "wireless renewal was not accepted");
    }

    static void rejectedRouteCase(List<String> errors, String path) throws ReflectiveOperationException {
        RouteState r = initDistanceFixture(false);
        approvedDetail(7, 2, 80);
        approvedDetail(8, 1, 80);
        check(approvedSnapshot(r, indexedSnapshot(1, 7, 80)) == 67 && c.lastIcon == 67, "P1-A initial right");
        android.os.Message queued = envelope();
        advance(1);
        renewSubscription();
        advance(1);
        Method gate = null;
        if (!path.equals("control")) {
            Message rejected = new Message(new Item(0, 5, 1), new Item(13, 5, 8));
            DanpungProjectionOwner.routeInput(q, s.ah, rejected, queued);
            check(Boolean.FALSE.equals(DanpungProjectionOwner.routeMessageToken(s.ah, rejected)),
                    "P1-A old envelope was not rejected");
            boolean parse = true;
            if (path.equals("gate")) {
                try {
                    gate = DanpungProjectionOwner.class.getMethod("routeApproved", Object.class, Object.class);
                    parse = Boolean.TRUE.equals(gate.invoke(null, s.ah, rejected));
                    checkCollect(errors, !parse, "P1-A routeApproved accepted old envelope");
                } catch (NoSuchMethodException absent) {
                    errors.add("P1-A routeApproved(Object,Object) missing");
                }
            }
            if (parse) {
                check(parseRouteSnapshot(r, rejected) == 0, "P1-A rejected snapshot rendered");
            } else {
                DanpungProjectionOwner.clearRouteMessageToken(s.ah, rejected);
            }
        }
        approvedDetail(7, 2, 79);
        approvedDetail(8, 1, 79);
        Message fresh = new Message(new Item(0, 5, 1), new Item(10, 6, 79));
        int writes = c.mains;
        input(fresh);
        check(DanpungProjectionOwner.routeMessageToken(s.ah, fresh) == DanpungProjectionOwner.routeToken(s.ah),
                "P1-A fresh snapshot did not bind the new ticket");
        int icon = 0;
        if (gate == null || Boolean.TRUE.equals(gate.invoke(null, s.ah, fresh))) {
            icon = parseRouteSnapshot(r, fresh);
        } else {
            DanpungProjectionOwner.clearRouteMessageToken(s.ah, fresh);
            errors.add("P1-A routeApproved rejected fresh snapshot");
        }
        checkCollect(errors, r.bd[0] == 7 && icon == 67 && c.lastIcon == 67 && c.mains == writes + 1,
                "P1-A " + path + " index=" + r.bd[0] + " icon=" + icon + " cluster=" + c.lastIcon);
    }

    static void oldManeuversAfterRenewal(List<String> errors) {
        RouteState r = initDistanceFixture(false);
        for (int i = 0; i < 65; i++) approvedDetail(i, 2, 80);
        check(s.ah.Am.get(1).size() == 65, "P1-B OEM maneuver count");
        check(approvedSnapshot(r, indexedSnapshot(1, 64, 80)) == 67, "P1-B same-ticket right control");
        renewSubscription();
        advance(1);
        int stale = 0;
        for (int i = 0; i < 65; i++) {
            if (approvedSnapshot(r, indexedSnapshot(1, i, 80)) != 0) stale++;
        }
        checkCollect(errors, stale == 0, "P1-B stale cross-subscription icons=" + stale + "/65");
    }

    static void wiredDistanceAndRetry(List<String> errors) {
        RouteState r = initDistanceFixture(true);
        Object token = DanpungProjectionOwner.routeToken(s.ah);
        boolean valid = DanpungProjectionOwner.routeTokenValid(s.ah, token);
        checkCollect(errors, token instanceof Long && valid, "P1-C wired Long token=" + (token instanceof Long)
                + " valid=" + valid);
        expectDistance(errors, "P1-C exact", distUpdate(r, 80, "80", 2, false), 67, null, 80);
        expectDistance(errors, "P1-C list", distUpdate(r, -1, null, -1, false), 67, null, 80);
        expectDistance(errors, "P1-C bogus km", distUpdate(r, -1, "9", 0, false), 0, null, 0);

        // Same USB owner, same output and component. Replace only the input
        // queue. The old maneuver is still reachable from the OEM table.
        r=initDistanceFixture(true);
        approvedDetail(7,2,80);
        Object previous=DanpungProjectionOwner.routeToken(s.ah);
        q=new Handler();
        int stale=approvedSnapshot(r,indexedSnapshot(1,7,80));
        checkCollect(errors,stale==0&&!DanpungProjectionOwner.routeTokenValid(s.ah,previous),
                "previous wired handler supplied icon="+stale);
        approvedDetail(7,2,80);
        int fresh=approvedSnapshot(r,indexedSnapshot(1,7,80));
        checkCollect(errors,fresh==67,"replacement wired handler supplied icon="+fresh);

        r = initDistanceFixture(true);
        SwitchCluster cluster = new SwitchCluster();
        s.ah.Ak = c = cluster;
        approvedDetail(7, 2, 80);
        check(approvedSnapshot(r, indexedSnapshot(1, 7, 80)) == 67 && c.lastIcon == 67, "P2-b initial right");
        approvedDetail(8, 51, 40);
        cluster.failures = 1;
        check(approvedSnapshot(r, indexedSnapshot(1, 8, 40)) == 0 && cluster.attempts == 1
                && cluster.failures == 0 && c.clears == 0, "P2-b transient failure was not consumed");
        advance(250);
        checkCollect(errors, c.clears == 1 && cluster.attempts == 2 && c.lastIcon == 0,
                "P2-b wired retry attempts=" + cluster.attempts + " clears=" + c.clears + " icon=" + c.lastIcon);
    }

    static void roundingAndMonotonicity(List<String> errors) {
        RouteState r = initDistanceFixture(false);
        r.aX = 82;
        check(distUpdate(r, 80, "0.1", 0, false).icon == 67, "P2-c1 initial rounded distance");
        r.aX = 79;
        DistOut rounded = distUpdate(r, -1, "0.1", 0, false);
        checkCollect(errors, rounded.icon == 67, "P2-c1 rounded 0.1 km at trip=79 icon=" + rounded.icon);

        r = initDistanceFixture(false);
        r.bd = new int[]{0};
        approvedDetail(0, 2, 120);
        r.aX = 150;
        expectDistance(errors, "P2-c2 anchor", distUpdate(r, 120, "120", 2, false), 67, null, 120);
        expectDistance(errors, "P2-c2 exact", distUpdateEx(r, 95, "95", 2, false, false, false), 67, null, 95);
        expectDistance(errors, "P2-c2 list", distUpdateEx(r, -1, null, -1, false, false, false), 67, null, 95);

        r = initDistanceFixture(false);
        expectDistance(errors, "P2-d first pair", distUpdate(r, -1, "120", 2, false), 67, null, 120);
        expectDistance(errors, "P2-d nearer pair", distUpdate(r, -1, "20", 2, false), 67, null, 20);
        expectDistance(errors, "P2-d 20->120", distUpdate(r, -1, "120", 2, false), 0, null, 0);
        r = initDistanceFixture(false);
        expectDistance(errors, "P2-d exact", distUpdate(r, 120, "120", 2, false), 67, null, 120);
        expectDistance(errors, "P2-d nearer pair", distUpdate(r, -1, "95", 2, false), 67, null, 95);
        expectDistance(errors, "P2-d 95->115", distUpdate(r, -1, "115", 2, false), 0, null, 0);
        r = initDistanceFixture(false);
        check(distUpdate(r, 80, "0.1", 0, false).icon == 67, "P2-d cross-unit setup");
        DistOut crossUnit = distUpdate(r, -1, "90", 2, false);
        expectDistance(errors, "P2-d cross-unit control", crossUnit, 67, null, 90);
        checkCollect(errors, crossUnit.clusterUnit == 0, "P2-d cross-unit expected meters, unit=" + crossUnit.clusterUnit);
    }

    static void waitingForDetail(List<String> errors, boolean arrival) {
        RouteState r = initDistanceFixture(false);
        s.ah.Am.get(1).remove(7);
        int meters = arrival ? 0 : 80;
        approvedSnapshot(r, indexedSnapshot(arrival ? 2 : 1, 7, meters));
        if (!arrival) {
            advance(11000);
            approvedSnapshot(r, indexedSnapshot(1, 7, meters));
            checkCollect(errors, s.ac.starts == 1, "P2-f fresh snapshot refreshes=" + s.ac.starts);
        }
        check(c.mains == 0 && s.ah.aCalls == 0, "waiting route rendered before detail");
        advance(10);
        approvedDetail(7, 2, meters);
        checkCollect(errors, s.ah.aCalls == 1 && c.mains == 1 && c.meters == meters
                        && (arrival || s.ac.starts == 1),
                (arrival ? "P2-e arrival" : "P2-f latestAge=10") + " renderCalls=" + s.ah.aCalls
                        + " meters=" + c.meters + " refreshes=" + s.ac.starts);
    }

    static void omittedComponentSignal(List<String> errors) {
        RouteState r = initDistanceFixture(false);
        expectDistance(errors, "P2-g stamp", distUpdate(r, 80, "80", 2, false), 67, null, 80);
        Message list = new Message(new Item(13, 5, 8));
        int addressed = DanpungCpTurn.routeSignal(s.ah, new Message(new Item(0, 5, 1), new Item(13, 5, 8)));
        int live = DanpungCpTurn.routeSignal(s.ah, list);
        int empty = DanpungCpTurn.routeSignal(s.ah, new Message(new Item[0]));
        int malformed = DanpungCpTurn.routeSignal(s.ah, new Message(new Item(13, 10, "8")));
        s.ah.Al.clear();
        int noRoute = DanpungCpTurn.routeSignal(s.ah, list);
        checkCollect(errors, addressed == 1 && live == 1 && empty == -1 && malformed == -1 && noRoute == -1,
                "P2-g addressed=" + addressed + " omitted=" + live + " empty=" + empty
                        + " malformed=" + malformed + " emptyAl=" + noRoute);
    }

    public static class RetryCluster extends SwitchCluster {
        Runnable afterHudClear, beforeMainClear;

        @Override public void updateTPTurnListNew(byte[] frame) {
            super.updateTPTurnListNew(frame);
            if (frame.length == 2 && afterHudClear != null) afterHudClear.run();
        }

        @Override public void updateTBTInfo(int icon, int side, float dir, float dist,
                                            int e, int f, int g, int h, int i) {
            if (icon == 0 && beforeMainClear != null) beforeMainClear.run();
            super.updateTBTInfo(icon, side, dir, dist, e, f, g, h, i);
        }

        void writeAaLeft() {
            updateTBTInfo(70, 0, 0, 21, 0, 0, 0, 0, 0);
            DanpungMainOwner.sent(DanpungMainOwner.AA);
        }
    }

    static Runnable dequeueClearRetry(RetryCluster cluster, boolean failHud) {
        RouteState r = startTurnClear(cluster);
        extras();
        advance(5001);
        cluster.failures = 1;
        cluster.failHud = failHud ? 1 : 0;
        check(boundaryTick(r, 1, 3051) == -99 && cluster.attempts == 1 && cluster.clears == 0
                && cluster.failHud == 0 && cluster.hudClears == (failHud ? 0 : 1), "initial clear fault");
        Handler.Entry retry = null;
        for (Handler.Entry entry : q.queue) {
            if (entry.due == Handler.nowMs + 250) {
                check(retry == null, "duplicate 250ms clear retry");
                retry = entry;
            }
        }
        check(retry != null && q.queue.remove(retry), "missing scheduled 250ms clear retry");
        advance(250);
        return retry.task;
    }

    static boolean awaitLatch(CountDownLatch latch) {
        try {
            return latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    static void retryTicketChange(List<String> errors, final boolean stop, boolean inFlight) {
        final RetryCluster cluster = new RetryCluster();
        Runnable retry = dequeueClearRetry(cluster, true);
        final Object old = DanpungProjectionOwner.routeToken(s.ah);
        check(old != null && DanpungProjectionOwner.routeTokenValid(s.ah, old), "initial retry ticket");
        final CountDownLatch atBoundary = new CountDownLatch(1);
        final CountDownLatch changed = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread ownerThread = new Thread(new Runnable() {
            public void run() {
                try {
                    check(awaitLatch(atBoundary), "retry did not reach scheduled boundary");
                    if (stop) DanpungProjectionOwner.routeStopped(s);
                    else renewSubscription();
                    check(!DanpungProjectionOwner.routeTokenValid(s.ah, old), "old ticket remained valid");
                } catch (Throwable error) {
                    failure.set(error);
                } finally {
                    changed.countDown();
                }
            }
        }, "test-cp-subscription");
        ownerThread.setDaemon(true);
        ownerThread.start();
        Runnable boundary = new Runnable() {
            public void run() {
                atBoundary.countDown();
                if (!awaitLatch(changed)) failure.set(new AssertionError("subscription change timed out"));
            }
        };
        if (inFlight) cluster.afterHudClear = boundary;
        else boundary.run();
        retry.run();
        check(awaitLatch(changed) && failure.get() == null, "retry rendezvous: " + failure.get());
        check(cluster.hudClears == (inFlight ? 1 : 0), "unexpected retry HUD boundary");
        checkCollect(errors, cluster.attempts == 1 && cluster.clears == 0 && !ownerMarkedClear(),
                "P2-a " + (inFlight ? "in-flight " : "dequeued ") + (stop ? "stop" : "renew")
                        + " clears=" + cluster.clears + " attempts=" + cluster.attempts
                        + " marked=" + ownerMarkedClear());
    }

    static void retryAfterAaWrite(List<String> errors, int mode) {
        final RetryCluster cluster = new RetryCluster();
        Runnable retry = dequeueClearRetry(cluster, mode == 1);
        Runnable aaWrite = new Runnable() {
            public void run() { cluster.writeAaLeft(); }
        };
        String phase;
        if (mode == 0) {
            phase = "dequeued";
            cluster.writeAaLeft();
        } else if (mode == 1) {
            phase = "in-flight";
            cluster.afterHudClear = aaWrite;
        } else if (mode == 2) {
            phase = "post-invoke";
            cluster.beforeMainClear = aaWrite;
        } else {
            throw new IllegalArgumentException("unknown retry mode " + mode);
        }
        retry.run();
        String marker = SystemProperties.get("sys.danpung.main", "");
        boolean aaOwner = marker.startsWith("1;1;") && marker.endsWith(";1");
        boolean markedClear = ownerMarkedClear();
        boolean ok = aaOwner && !markedClear;
        // Once the OEM endpoint has accepted the Binder call, DiPO can only protect the receipt.
        if (mode != 2) ok = ok && cluster.lastIcon == 70 && cluster.clears == 0;
        if (mode == 1) ok = ok && cluster.hudClears == 1;
        checkCollect(errors, ok, "P1-AA " + phase + " aaOwner=" + aaOwner + " markedClear=" + markedClear
                + " finalIcon=" + cluster.lastIcon + " cpClears=" + cluster.clears + " hudClears=" + cluster.hudClears);
    }

    static void wiredFenceAndRounding() {
        List<String> errors = new ArrayList<String>();
        try {
            rejectedRouteCase(errors, "control");
            rejectedRouteCase(errors, "gate");
            rejectedRouteCase(errors, "fallback");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        oldManeuversAfterRenewal(errors);
        wiredDistanceAndRetry(errors);
        retryTicketChange(errors, false, false);
        retryTicketChange(errors, true, false);
        retryTicketChange(errors, false, true);
        retryTicketChange(errors, true, true);
        retryAfterAaWrite(errors, 0);
        retryAfterAaWrite(errors, 1);
        retryAfterAaWrite(errors, 2);
        roundingAndMonotonicity(errors);
        waitingForDetail(errors, true);
        waitingForDetail(errors, false);
        omittedComponentSignal(errors);
        failIfErrors(errors);
        System.out.println("wired-fence-and-rounding=ok");
    }

    static RouteState startRightTurn() {
        RouteState r = initDistanceFixture(false);
        approvedDetail(7, 2, 80);
        check(approvedSnapshot(r, indexedSnapshot(1, 7, 80)) == 67 && c.lastIcon == 67 && c.meters == 80,
                "initial active right turn at 80 m");
        return r;
    }

    static Message lanePacket(int id, int value) {
        return new Message(new Item(0, 5, 1), new Item(id, id == 18 ? 8 : 5, value));
    }

    static Map<?, ?> turnRecords(String name) throws ReflectiveOperationException {
        java.lang.reflect.Field field = DanpungCpTurn.class.getDeclaredField(name);
        field.setAccessible(true);
        Map<?, ?> records = (Map<?, ?>)field.get(null);
        Map<Object, Map<String, Object>> snapshot = new LinkedHashMap<Object, Map<String, Object>>();
        for (Map.Entry<?, ?> entry : records.entrySet()) {
            Object record = entry.getValue();
            Map<String, Object> values = new LinkedHashMap<String, Object>();
            for (java.lang.reflect.Field member : record.getClass().getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(member.getModifiers())) continue;
                member.setAccessible(true);
                Object value = member.get(record);
                if (value instanceof java.lang.ref.WeakReference<?>) {
                    value = ((java.lang.ref.WeakReference<?>)value).get();
                }
                if (value instanceof int[]) value = Arrays.toString((int[])value);
                values.put(member.getName(), value);
            }
            snapshot.put(entry.getKey(), values);
        }
        return snapshot;
    }

    static void laneOnlyDispatch(List<String> errors, RouteState r, int id, int value, boolean pending)
            throws ReflectiveOperationException {
        Message msg = lanePacket(id, value);
        Method read = DanpungCpLaneSet.class.getDeclaredMethod("readRoute", Object.class);
        read.setAccessible(true);
        int[] fields = (int[])read.invoke(null, msg);
        check(fields[id - 15] == value, "lane reader did not recognize item " + id);
        Map<?, ?> waiting = turnRecords("WAITING");
        Map<?, ?> distance = turnRecords("LAST_DIST");
        Map<?, ?> indices = turnRecords("APPROVED_INDEX");
        check(waiting.containsKey(1) == pending && distance.containsKey(1) && indices.containsKey(1),
                "missing baseline route records");
        int writes = c.mains;
        DanpungCpRoute.route(msg);
        input(msg);
        boolean gate = DanpungProjectionOwner.routeApproved(s.ah, msg);
        int rawSignal = DanpungCpRoute.routeSignal(msg, 1);
        int signal = DanpungCpTurn.routeSignal(s.ah, msg);
        int icon;
        if (gate) {
            // The post-u.c lane consumer precedes routeUpdated in the DiPO handler.
            icon = parseRouteSnapshot(r, msg, true);
        } else {
            // Exercise the downstream contracts independently even on the pre-fix gate failure.
            icon = DanpungCpTurn.projection(s.ah, 1, r, 67);
            DanpungCpTurn.routeUpdated(s.ah, msg);
        }
        boolean kept = waiting.equals(turnRecords("WAITING")) && distance.equals(turnRecords("LAST_DIST"))
                && indices.equals(turnRecords("APPROVED_INDEX"));
        checkCollect(errors, gate && rawSignal == -1 && signal == -1 && icon == 0 && kept
                        && c.mains == writes && c.clears == 0 && (pending || (c.lastIcon == 67 && c.meters > 0)),
                "P1-3 item" + id + "=" + value + " pending=" + pending + " gate=" + gate
                        + " signals=" + rawSignal + "/" + signal + " icon=" + icon + " recordsIntact=" + kept
                        + " clears=" + c.clears + " meters=" + c.meters);
    }

    static void lanePassthrough(List<String> errors) throws ReflectiveOperationException {
        RouteState r = startRightTurn();
        laneOnlyDispatch(errors, r, 16, 1, false);
        laneOnlyDispatch(errors, r, 17, 1, false);
        advance(50000);
        checkCollect(errors, s.ac.starts == 1 && c.clears == 0, "P1-3 50s probes=" + s.ac.starts + " clears=" + c.clears);
        laneOnlyDispatch(errors, r, 18, 0, false);
        advance(10000);
        checkCollect(errors, s.ac.starts == 1 && c.clears == 1 && c.lastIcon == 0,
                "P1-3 60s probes=" + s.ac.starts + " clears=" + c.clears + " icon=" + c.lastIcon);

        // A second route exercises preservation of a populated WAITING[1].
        r = initDistanceFixture(false);
        renewSubscription();
        android.os.Message atAcceptance = envelope();
        advance(1);
        s.ah.Am.get(1).remove(7);
        approvedSnapshot(r, indexedSnapshot(1, 7, 80));
        Message early = lanePacket(18, 0);
        DanpungProjectionOwner.routeInput(q, s.ah, early, atAcceptance);
        checkCollect(errors, !DanpungProjectionOwner.routeApproved(s.ah, early), "P1-3 pre-accept lane hide approved");
        DanpungProjectionOwner.clearRouteMessageToken(s.ah, early);
        Message malformed = lanePacket(18, 2);
        input(malformed);
        checkCollect(errors, !DanpungProjectionOwner.routeApproved(s.ah, malformed), "P1-3 invalid item18=2 approved");
        DanpungProjectionOwner.clearRouteMessageToken(s.ah, malformed);
        advance(1000); // A lane-only dispatch must not refresh the pending detail's timestamp in place.
        laneOnlyDispatch(errors, r, 18, 0, true);
        approvedDetail(7, 2, 80);
        checkCollect(errors, s.ah.aCalls == 1 && c.meters == 80, "P1-3 pending 80m detail lost");
    }

    static void expiryStamp(List<String> errors, boolean expire) throws ReflectiveOperationException {
        RouteState r = startRightTurn();
        Object old = s.ah.Am.get(1).get(7);
        Object t1 = DanpungProjectionOwner.routeToken(s.ah);
        Method stamp = DanpungCpStandard.class.getDeclaredMethod("maneuverStamp", Object.class);
        stamp.setAccessible(true);
        check(t1 != null && stamp.invoke(null, old) == t1, "missing initial maneuver stamp");
        if (expire) {
            advance(50000);
            check(s.ac.starts == 1 && c.clears == 0, "P1-2 50s probe");
            advance(10000);
            check(c.clears == 1 && c.lastIcon == 0, "P1-2 60s expiry did not clear main");
        }
        boolean retained = stamp.invoke(null, old) == t1;
        renewSubscription();
        advance(1);
        check(s.ah.Am.get(1).get(7) == old && !DanpungProjectionOwner.routeTokenValid(s.ah, t1),
                "P1-2 did not keep the original OEM object across renewal");
        int oldIcon = approvedSnapshot(r, indexedSnapshot(1, 7, 80));
        approvedDetail(7, 2, 80);
        int freshIcon = approvedSnapshot(r, indexedSnapshot(1, 7, 80));
        checkCollect(errors, retained && oldIcon == 0 && freshIcon == 67 && c.lastIcon == 67,
                "P1-2 expiry=" + expire + " stampRetained=" + retained + " oldIcon=" + oldIcon + " freshIcon=" + freshIcon);
    }

    static void dispatchTicketChange(List<String> errors, final boolean stop) throws InterruptedException {
        RouteState r = startRightTurn();
        approvedDetail(8, 1, 79);
        Object t1 = DanpungProjectionOwner.routeToken(s.ah);
        Message msg8 = indexedSnapshot(1, 8, 79);
        input(msg8);
        check(t1 != null && DanpungProjectionOwner.routeMessageToken(s.ah, msg8) == t1,
                "P1-1 snapshot did not bind to t1");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread owner = new Thread(new Runnable() {
            public void run() {
                try {
                    if (stop) DanpungProjectionOwner.routeStopped(s);
                    else renewSubscription();
                } catch (Throwable e) {
                    failure.set(e);
                }
            }
        }, "test-post-input-ticket-change");
        owner.setDaemon(true);
        owner.start();
        owner.join(3000);
        check(!owner.isAlive() && failure.get() == null && !DanpungProjectionOwner.routeTokenValid(s.ah, t1),
                "P1-1 owner transition did not complete: " + failure.get());
        boolean gate = DanpungProjectionOwner.routeApproved(s.ah, msg8);
        boolean rejected = Boolean.FALSE.equals(DanpungProjectionOwner.routeMessageToken(s.ah, msg8));
        int staleIcon = 0;
        if (gate) staleIcon = parseRouteSnapshot(r, msg8);
        else DanpungProjectionOwner.clearRouteMessageToken(s.ah, msg8);
        checkCollect(errors, !gate && rejected && staleIcon == 0,
                "P1-1 " + (stop ? "stop" : "renew") + " gate=" + gate + " rejectedToken=" + rejected
                        + " staleIcon=" + staleIcon);
        if (!stop) {
            advance(1);
            approvedDetail(7, 2, 79);
            approvedDetail(8, 1, 79);
            int icon = approvedSnapshot(r, new Message(new Item(0, 5, 1), new Item(10, 6, 79)));
            checkCollect(errors, r.bd[0] == 7 && icon == 67 && c.lastIcon == 67,
                    "P1-1 omitted item13 index=" + r.bd[0] + " icon=" + icon + " cluster=" + c.lastIcon);
        }
    }

    static void displayRebound(List<String> errors) {
        RouteState r = initDistanceFixture(false);
        expectDistance(errors, "P2-1 exact", distUpdate(r, 120, "120", 2, false), 67, null, 120);
        expectDistance(errors, "P2-1 descent", distUpdate(r, -1, "95", 2, false), 67, null, 95);
        expectDistance(errors, "P2-1 first jump", distUpdate(r, -1, "115", 2, false), 0, null, 0);
        expectDistance(errors, "P2-1 repeat jump 114", distUpdate(r, -1, "114", 2, false), 0, null, 0);
        expectDistance(errors, "P2-1 recovery", distUpdate(r, -1, "90", 2, false), 67, null, 90);
    }

    static void fullIndexRestoreAndBounds(List<String> errors) {
        RouteState r = initDistanceFixture(false);
        renewSubscription();
        android.os.Message queued = envelope();
        advance(1);
        approvedDetail(7, 2, 80);
        Message good = new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(10, 6, 80),
                new Item(13, 5, new int[]{7, 11}));
        check(approvedSnapshot(r, good) == 67 && Arrays.equals(r.bd, new int[]{7, 11}), "P2-2 approved list setup");
        Message bad = new Message(new Item(0, 5, 1), new Item(13, 5, new int[]{8, 12}));
        DanpungProjectionOwner.routeInput(q, s.ah, bad, queued);
        check(!DanpungProjectionOwner.routeApproved(s.ah, bad), "P2-2 fallback requires rejected input");
        r.bd = new int[]{8, 12}; // Direct Java caller runs the OEM store despite the rejection.
        DanpungCpTurn.routeUpdated(s.ah, bad);
        checkCollect(errors, Arrays.equals(r.bd, new int[]{7, 11}), "P2-2 restored=" + Arrays.toString(r.bd));
        Message omitted = new Message(new Item(13, 5, 8));
        for (int state : new int[]{-1, 4}) {
            r.aR = state;
            int signal = DanpungCpTurn.routeSignal(s.ah, omitted);
            checkCollect(errors, signal == -1, "P2-2 omitted item0 aR=" + state + " signal=" + signal);
        }
        r.aR = 1;
        int signal = DanpungCpTurn.routeSignal(s.ah, new Message(new Item(0, 5, 1), new Item(13, 5, new int[]{7, -1})));
        checkCollect(errors, signal == -1, "P2-2 item13=[7,-1] signal=" + signal);
    }

    static void lanePassthroughAndExpiryStamp() {
        List<String> errors = new ArrayList<String>();
        try {
            lanePassthrough(errors);
            expiryStamp(errors, false);
            expiryStamp(errors, true);
            dispatchTicketChange(errors, false);
            dispatchTicketChange(errors, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        displayRebound(errors);
        fullIndexRestoreAndBounds(errors);
        failIfErrors(errors);
        System.out.println("lane-passthrough-and-expiry-stamp=ok");
    }

    static RouteState strictLaneRightTurn(boolean wired) {
        RouteState r = initDistanceFixture(wired);
        approvedDetail(7, 2, 80);
        check(approvedSnapshot(r, indexedSnapshot(1, 7, 80)) == 67 && c.lastIcon == 67 && c.meters == 80,
                "strict lane setup: expected right turn at 80m");
        return r;
    }

    static void wiredLaneBounds(List<String> errors) {
        Item[] fields = {new Item(18, 8, 2), new Item(18, 10, "0"), new Item(18, 8, 0)};
        String[] labels = {"out-of-range", "string", "valid-hide"};
        for (int i = 0; i < fields.length; i++) {
            // Isolate packets so an erroneous blank cannot contaminate the valid control.
            RouteState r = strictLaneRightTurn(true);
            advance(11001);
            Message msg = new Message(new Item(0, 5, 1), fields[i]);
            input(msg);
            boolean gate = DanpungProjectionOwner.routeApproved(s.ah, msg);
            if (gate) parseRouteSnapshot(r, msg, true);
            else DanpungProjectionOwner.clearRouteMessageToken(s.ah, msg);
            checkCollect(errors, gate == (i == 2) && c.clears == 0 && c.lastIcon == 67,
                    "A " + labels[i] + " gate=" + gate + " clears=" + c.clears + " icon=" + c.lastIcon);
        }
    }

    static void lanePayloadShape(List<String> errors, boolean wired) {
        strictLaneRightTurn(wired);
        Item address = new Item(0, 5, 1);
        Item show = new Item(18, 8, 1);
        Item hide = new Item(18, 8, 0);
        Message[] packets = {new Message(address, show, hide), new Message(address, hide, show),
                new Message(address, new Item(18, 8, new int[]{1, 0})),
                new Message(address, hide, new Item(15, 5, 1))};
        String[] labels = {"dup10", "dup01", "vec18", "piggy"};
        for (int i = 0; i < packets.length; i++) {
            Message msg = packets[i];
            input(msg);
            boolean gate = DanpungProjectionOwner.routeApproved(s.ah, msg);
            if (gate) {
                DanpungCpLaneSet.route(s.ah, msg);
                DanpungCpTurn.routeUpdated(s.ah, msg);
            } else {
                DanpungProjectionOwner.clearRouteMessageToken(s.ah, msg);
            }
            checkCollect(errors, !gate && c.laneClears == 0 && c.clears == 0 && c.lastIcon == 67,
                    "B wired=" + wired + " " + labels[i] + " gate=" + gate + " laneClears=" + c.laneClears
                            + " clears=" + c.clears + " icon=" + c.lastIcon);
        }
    }

    static void laneAddressBounds(List<String> errors) throws ReflectiveOperationException {
        RouteState r = initDistanceFixture(false);
        renewSubscription();
        advance(1);
        s.ah.Am.get(1).remove(7);
        approvedSnapshot(r, indexedSnapshot(1, 7, 80));
        check(DanpungCpTurn.routeReceipt(s.ah) == null && turnRecords("WAITING").containsKey(1),
                "C1 pending route setup");
        Message foreign = new Message(new Item(0, 5, 2), new Item(18, 8, 0));
        input(foreign);
        boolean gate = DanpungProjectionOwner.routeApproved(s.ah, foreign);
        boolean waiting = turnRecords("WAITING").containsKey(1);
        DanpungProjectionOwner.clearRouteMessageToken(s.ah, foreign);
        checkCollect(errors, !gate && waiting, "C1 foreign gate=" + gate + " waiting=" + waiting);

        startRightTurn();
        check(DanpungCpTurn.routeReceipt(s.ah) != null, "C2 active route setup");
        Message multi = new Message(new Item(0, 5, new int[]{1, 2}), new Item(18, 8, 0));
        input(multi);
        gate = DanpungProjectionOwner.routeApproved(s.ah, multi);
        DanpungProjectionOwner.clearRouteMessageToken(s.ah, multi);
        checkCollect(errors, !gate && c.hudClears == 0 && c.clears == 0,
                "C2 multi gate=" + gate + " hudClears=" + c.hudClears + " clears=" + c.clears);
    }

    static void pendingLaneDistance(List<String> errors, boolean sendLane) throws ReflectiveOperationException {
        RouteState r = initDistanceFixture(false);
        renewSubscription();
        advance(1);
        s.ah.Am.get(1).remove(7);
        Message snap = new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(13, 5, 7),
                new Item(10, 6, 45), new Item(11, 10, "0.9"), new Item(12, 8, 0));
        r.bb = "0.9";
        r.bc = 0;
        approvedSnapshot(r, snap);
        check(DanpungCpStandard.exactMeters(r) == 45 && turnRecords("WAITING").containsKey(1),
                "D missing pending exact 45m");
        if (sendLane) {
            Message lane = lanePacket(18, 0);
            input(lane);
            boolean gate = DanpungProjectionOwner.routeApproved(s.ah, lane);
            DanpungCpStandard.routeBegin(r);
            boolean during = DanpungCpTurn.guidanceAllowed();
            int exact = DanpungCpStandard.exactMeters(r);
            DanpungCpLaneSet.route(s.ah, lane);
            DanpungCpTurn.routeUpdated(s.ah, lane);
            boolean after = DanpungCpTurn.guidanceAllowed();
            checkCollect(errors, gate && !during && after && exact == 45,
                    "D lane gate=" + gate + " guidanceDuring=" + during + " guidanceAfter=" + after + " exact=" + exact);
        }
        approvedDetail(7, 2, 45);
        int icon = DanpungCpTurn.projection(s.ah, 1, r, 67);
        int distance = DanpungCpStandard.prepareDistance(s.ah, 1, r);
        int[] format = DanpungCpTurn.format(s.ah, 1, r, 67);
        checkCollect(errors, s.ah.aCalls == 1 && icon == 67 && distance == 45 && format != null,
                "D detail afterLane=" + sendLane + " calls=" + s.ah.aCalls + " icon=" + icon
                        + " prepareDistance=" + distance + " formatPresent=" + (format != null));
    }

    static void displayCreep(List<String> errors) {
        RouteState r = initDistanceFixture(false);
        expectDistance(errors, "E-exact", distUpdate(r, 120, "120", 2, false), 67, null, 120);
        expectDistance(errors, "E-95", distUpdate(r, -1, "95", 2, false), 67, null, 95);
        expectDistance(errors, "E-115", distUpdate(r, -1, "115", 2, false), 0, null, 0);
        expectDistance(errors, "E-114", distUpdate(r, -1, "114", 2, false), 0, null, 0);
        int accepted = 0;
        for (int d = 97; d <= 115; d += 2) {
            if (distUpdate(r, -1, Integer.toString(d), 2, false).icon != 0) accepted++;
        }
        checkCollect(errors, accepted == 0, "E +2m steps accepted=" + accepted + "/10");
        expectDistance(errors, "E cross-unit rebound", distUpdate(r, -1, "0.1", 0, false), 0, null, 0);
        expectDistance(errors, "E-90", distUpdate(r, -1, "90", 2, false), 67, null, 90);
        r = initDistanceFixture(false);
        checkCollect(errors, distUpdate(r, 80, "0.1", 0, false).icon == 67, "E coarse-to-fine setup");
        expectDistance(errors, "E coarse-to-fine control", distUpdate(r, -1, "90", 2, false), 67, null, 90);
    }

    static void laneStrictAndCreep() {
        List<String> errors = new ArrayList<String>();
        wiredLaneBounds(errors);
        lanePayloadShape(errors, false);
        lanePayloadShape(errors, true);
        try {
            laneAddressBounds(errors);
            pendingLaneDistance(errors, false);
            pendingLaneDistance(errors, true);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        displayCreep(errors);
        failIfErrors(errors);
        System.out.println("lane-strict-and-creep=ok");
    }

    static void stockAuxItem(List<String> errors, boolean wired, Item item, boolean valid) {
        Message msg = new Message(new Item(0, 5, 1), item);
        int signal = DanpungCpTurn.routeSignal(s.ah, msg);
        input(msg);
        boolean gate = DanpungProjectionOwner.routeApproved(s.ah, msg);
        DanpungProjectionOwner.clearRouteMessageToken(s.ah, msg);
        checkCollect(errors, signal == (valid ? 1 : -1) && gate == valid,
                "aux wired=" + wired + " id=" + item.id + " type=" + item.type + " signal=" + signal + " gate=" + gate);
    }

    static void stockAuxItems(List<String> errors, boolean wired) {
        strictLaneRightTurn(wired);
        stockAuxItem(errors, wired, new Item(5, 3, 1200L), true);
        stockAuxItem(errors, wired, new Item(6, 7, 600L), true);
        stockAuxItem(errors, wired, new Item(15, 9, 1), true);
        stockAuxItem(errors, wired, new Item(20, 9, 1), true);
        stockAuxItem(errors, wired, new Item(5, 6, 1200), false);
        stockAuxItem(errors, wired, new Item(15, 5, 1), false);
    }

    static void mixedLaneDistance(List<String> errors, boolean wired, String label, boolean validHide, Item... lane) {
        RouteState r = strictLaneRightTurn(wired);
        kr.danpung.test.RuntimeFixture.resetCpLanes();
        // Each six-byte TLV contains length, id and value in network order: status=1, angle=0.
        byte[] oneLane = {0, 6, 0, 1, 0, 1, 0, 6, 0, 2, 0, 0};
        Message group = new Message(new Item(1, new byte[]{0}), new Item(2, oneLane));
        DanpungCpLaneSet.collect(group, null, null, null, null);
        DanpungCpLaneSet.route(s.ah, new Message(new Item(0, 5, 1), new Item(1, 8, 1),
                new Item(16, 5, 0), new Item(17, 5, 1), new Item(18, 8, 1)));
        check(c.lanes >= 1 && c.laneClears == 0, "missing initial one-lane F1: " + label);

        int meters = validHide ? 78 : 79;
        List<Item> items = new ArrayList<Item>();
        items.add(new Item(0, 5, 1));
        items.add(new Item(10, 6, meters));
        items.addAll(Arrays.asList(lane));
        Message msg = new Message(items.toArray(new Item[0]));
        int writes = c.mains;
        input(msg);
        boolean gate = DanpungProjectionOwner.routeApproved(s.ah, msg);
        int icon = 0;
        if (gate) icon = parseRouteSnapshot(r, msg, true);
        else DanpungProjectionOwner.clearRouteMessageToken(s.ah, msg);
        checkCollect(errors, gate && icon == 67 && c.mains == writes + 1 && c.meters == meters
                        && c.laneClears == (validHide ? 1 : 0),
                "mixed wired=" + wired + " " + label + " gate=" + gate + " icon=" + icon
                        + " meters=" + c.meters + " laneClears=" + c.laneClears);
    }

    static void mixedLanePackets(List<String> errors, boolean wired) {
        Item show = new Item(18, 8, 1);
        Item hide = new Item(18, 8, 0);
        mixedLaneDistance(errors, wired, "show-hide", false, show, hide);
        mixedLaneDistance(errors, wired, "hide-show", false, hide, show);
        mixedLaneDistance(errors, wired, "vector", false, new Item(18, 8, new int[]{0, 1}));
        mixedLaneDistance(errors, wired, "range", false, new Item(18, 8, 2));
        mixedLaneDistance(errors, wired, "string", false, new Item(18, 10, "0"));
        mixedLaneDistance(errors, wired, "valid-hide", true, hide);
    }

    static void kindZeroBound(List<String> errors, String label, boolean initialExact, int[] rebounds, Item... fields) {
        RouteState r = initDistanceFixture(false);
        expectDistance(errors, label + " initial", distUpdate(r, initialExact ? 120 : -1, "120", 2, false), 67, null, 120);
        expectDistance(errors, label + " bound", distUpdate(r, -1, "95", 2, false), 67, null, 95);

        List<Item> items = new ArrayList<Item>();
        items.add(new Item(0, 5, 1));
        items.addAll(Arrays.asList(fields));
        Message msg = new Message(items.toArray(new Item[0]));
        advance(100);
        input(msg);
        DanpungCpStandard.routeBegin(r);
        for (Item item : fields) {
            switch (item.id) {
                case 7:
                    r.aX = item.value;
                    DanpungCpStandard.rawTrip(r, r.aX);
                    break;
                case 10:
                    r.ba = item.value;
                    DanpungCpStandard.rawDistance(r, r.ba);
                    break;
                case 11: r.bb = item.strValue; break;
                case 12: r.bc = item.value; break;
                default: throw new AssertionError("unexpected distance fixture item " + item.id);
            }
        }
        int icon = DanpungCpTurn.projection(s.ah, 1, r, 67);
        DanpungCpTurn.routeUpdated(s.ah, msg);
        checkCollect(errors, icon == 0, label + " non-pair icon=" + icon);
        for (int meters : rebounds) {
            DistOut rebound = distUpdate(r, -1, Integer.toString(meters), 2, false);
            expectDistance(errors, label + " rebound " + meters, rebound, 0, null, 0);
        }
        expectDistance(errors, label + " recovery", distUpdate(r, -1, "90", 2, false), 67, null, 90);
    }

    static void auxItemsMixedLaneAndKindZeroBound() {
        List<String> errors = new ArrayList<String>();
        for (boolean wired : new boolean[]{false, true}) {
            stockAuxItems(errors, wired);
            mixedLanePackets(errors, wired);
        }
        kindZeroBound(errors, "A1", true, new int[]{500, 115}, new Item(11, 10, "90"));
        kindZeroBound(errors, "A2", true, new int[]{500}, new Item(11, 10, "+95"), new Item(12, 8, 2));
        kindZeroBound(errors, "A3", true, new int[]{500}, new Item(10, 6, 95), new Item(10, 6, 95));
        kindZeroBound(errors, "A4", false, new int[]{500}, new Item(7, 6, 900));
        kindZeroBound(errors, "A6", true, new int[]{115}, new Item(12, 8, 2));
        failIfErrors(errors);
        System.out.println("aux-items-mixed-lane-and-kind0-bound=ok");
    }

    // Replay only the supplied fields. OEM route fields absent from this packet stay sticky.
    static int sparseDistanceIcon(RouteState r, Item... fields) {
        List<Item> items = new ArrayList<Item>();
        items.add(new Item(0, 5, 1));
        items.addAll(Arrays.asList(fields));
        Message msg = new Message(items.toArray(new Item[0]));
        advance(100);
        input(msg);
        DanpungCpStandard.routeBegin(r);
        for (Item field : fields) {
            switch (field.id) {
                case 7:
                    r.aX = field.value;
                    DanpungCpStandard.rawTrip(r, r.aX);
                    break;
                case 10:
                    r.ba = field.value;
                    DanpungCpStandard.rawDistance(r, r.ba);
                    break;
                case 11: r.bb = field.strValue; break;
                case 12: r.bc = field.value; break;
                default: throw new AssertionError("unexpected sparse distance field " + field.id);
            }
        }
        int icon = DanpungCpTurn.projection(s.ah, 1, r, 67);
        DanpungCpTurn.routeUpdated(s.ah, msg);
        return icon;
    }

    static void expectSparseZero(List<String> errors, String label, RouteState r, Item... fields) {
        int icon = sparseDistanceIcon(r, fields);
        checkCollect(errors, icon == 0, label + " sparse icon=" + icon);
    }

    static RouteState repeatAnchor(List<String> errors, String label, boolean wired, boolean exact) {
        RouteState r = initDistanceFixture(wired);
        expectDistance(errors, label + " initial", distUpdate(r, exact ? 120 : -1, "120", 2, false), 67, null, 120);
        expectDistance(errors, label + " anchor", distUpdate(r, -1, "95", 2, false), 67, null, 95);
        return r;
    }

    static void unitOnlyRepeat(List<String> errors, boolean wired, boolean atBoundary) {
        String label = (wired ? "wired" : "wireless") + (atBoundary ? " +9999ms" : " unit-only");
        RouteState r = repeatAnchor(errors, label, wired, true);
        long stamp = SystemClock.elapsedRealtime();
        expectSparseZero(errors, label, r, new Item(12, 8, 2));
        if (atBoundary) {
            // distUpdate advances another 100 ms before dispatch.
            advance(stamp + 9999L - SystemClock.elapsedRealtime() - 100L);
        }
        expectDistance(errors, label + " repeat 1", distUpdate(r, -1, "95", 2, false), 67, null, 95);
        if (atBoundary) {
            long age = SystemClock.elapsedRealtime() - stamp;
            checkCollect(errors, age == 9999L, label + " actual stamp age=" + age);
            return;
        }
        expectDistance(errors, label + " repeat 2", distUpdate(r, -1, "95", 2, false), 67, null, 95);
        expectDistance(errors, label + " upward", distUpdate(r, -1, "115", 2, false), 0, null, 0);
        expectDistance(errors, label + " recovery", distUpdate(r, -1, "90", 2, false), 67, null, 90);
    }

    static void partialPacketRepeat(List<String> errors, String label, boolean exact, Item... fields) {
        for (boolean withRebound : new boolean[]{true, false}) {
            // Isolate the repeat immediately after kind 0 from the repeat after rejecting 500 m.
            String path = label + (withRebound ? " after 500" : " direct");
            RouteState r = repeatAnchor(errors, path, false, exact);
            expectSparseZero(errors, path, r, fields);
            if (withRebound) {
                expectDistance(errors, path + " rebound", distUpdateEx(r, -1, "500", 2, false, false, false), 0, null, 0);
            }
            expectDistance(errors, path + " repeat", distUpdateEx(r, -1, "95", 2, false, false, false), 67, null, 95);
        }
    }

    static void exactOnlyRepeat(List<String> errors, boolean addressedOnly) {
        String label = addressedOnly ? "exact-only {0,10}" : "exact-only indexed";
        RouteState r = initDistanceFixture(false);
        expectDistance(errors, label + " initial", distUpdate(r, 95, "95", 2, false), 67, null, 95);
        int icon = addressedOnly ? sparseDistanceIcon(r, new Item(10, 6, 95))
                : distUpdate(r, 95, null, -1, false).icon;
        checkCollect(errors, icon == 67 && "95".equals(r.bb) && r.bc == 2,
                label + " intermediate icon=" + icon + " stored=" + r.bb + "/" + r.bc);
        expectDistance(errors, label + " repeat", distUpdate(r, -1, "95", 2, false), 67, null, 95);
    }

    static void kindZeroSameDistanceRepeat() {
        List<String> errors = new ArrayList<String>();
        for (boolean wired : new boolean[]{false, true}) {
            unitOnlyRepeat(errors, wired, false);
            unitOnlyRepeat(errors, wired, true);
        }
        RouteState r = initDistanceFixture(false);
        expectDistance(errors, "KM_0.3 initial", distUpdate(r, -1, "0.3", 0, false), 67, null, 0.3f);
        expectSparseZero(errors, "KM_0.3", r, new Item(7, 6, 2840));
        expectDistance(errors, "KM_0.3 repeat", distUpdateEx(r, -1, "0.3", 0, false, false, false), 67, null, 0.3f);
        expectDistance(errors, "KM_0.3 upward", distUpdateEx(r, -1, "0.4", 0, false, false, false), 0, null, 0);
        partialPacketRepeat(errors, "A1", true, new Item(11, 10, "90"));
        partialPacketRepeat(errors, "A2", true, new Item(11, 10, "+95"), new Item(12, 8, 2));
        partialPacketRepeat(errors, "A3", true, new Item(10, 6, 95), new Item(10, 6, 95));
        partialPacketRepeat(errors, "A4", false, new Item(7, 6, 900));
        exactOnlyRepeat(errors, false);
        exactOnlyRepeat(errors, true);

        r = initDistanceFixture(false);
        expectDistance(errors, "contradiction exact", distUpdate(r, 45, "0.9", 0, false), 67, 45, 45);
        expectSparseZero(errors, "contradiction", r, new Item(12, 8, 0));
        expectDistance(errors, "contradiction repeat", distUpdate(r, -1, "0.9", 0, false), 0, null, 0);
        expectDistance(errors, "contradiction recovery", distUpdate(r, -1, "45", 2, false), 67, null, 45);
        failIfErrors(errors);
        System.out.println("kind0-same-distance-repeat=ok");
    }

    static void roundedKmRepeat(List<String> errors, boolean wired, int meters, String rounded,
                                String nextKm, boolean addressedOnly) {
        String label = (wired ? "wired " : "wireless ") + meters + "m " + (addressedOnly ? "{0,10}" : "indexed");
        RouteState r = initDistanceFixture(wired);
        // Use the OEM write path for the first pair so a later erroneous clear reaches this cluster.
        r.bb = rounded;
        r.bc = 0;
        Message first = new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(13, 5, 7),
                new Item(10, 6, meters), new Item(11, 10, rounded), new Item(12, 8, 0));
        int initial = approvedSnapshot(r, first);
        checkCollect(errors, initial == 67 && c.mains == 1 && c.lastIcon == 67 && c.clears == 0
                        && DanpungCpTurn.routeReceipt(s.ah) != null,
                label + " initial icon=" + initial + " mainWrites=" + c.mains + " clears=" + c.clears);
        int exact = addressedOnly ? sparseDistanceIcon(r, new Item(10, 6, meters))
                : distUpdate(r, meters, null, -1, false).icon;
        checkCollect(errors, exact == 67 && rounded.equals(r.bb) && r.bc == 0 && c.clears == 0,
                label + " exact-only icon=" + exact + " stored=" + r.bb + "/" + r.bc + " clears=" + c.clears);
        for (int i = 1; i <= 2; i++) {
            DistOut repeat = distUpdate(r, -1, rounded, 0, false);
            checkCollect(errors, repeat.icon == 67 && c.clears == 0 && c.lastIcon == 67,
                    label + " repeat=" + i + " icon=" + repeat.icon + " clears=" + c.clears);
        }
        expectDistance(errors, label + " next km", distUpdate(r, -1, nextKm, 0, false), 0, null, 0);
        if (meters == 80) {
            expectDistance(errors, label + " upward 115m", distUpdate(r, -1, "115", 2, false), 0, null, 0);
        }
        expectDistance(errors, label + " recovery", distUpdate(r, -1, Integer.toString(meters), 2, false),
                67, null, meters);
    }

    static void exactFirstKm(List<String> errors, boolean wired) {
        String label = (wired ? "wired" : "wireless") + " exact-first";
        RouteState r = initDistanceFixture(wired);
        expectDistance(errors, label + " initial", distUpdate(r, 80, null, -1, false), 67, null, 80);
        for (int i = 1; i <= 2; i++) {
            DistOut repeat = distUpdate(r, -1, "0.1", 0, false);
            checkCollect(errors, repeat.icon == 67, label + " 0.1km packet=" + i + " icon=" + repeat.icon);
        }
        expectDistance(errors, label + " next km", distUpdate(r, -1, "0.2", 0, false), 0, null, 0);
    }

    static void roundedKmNegativeControls(List<String> errors, boolean wired) {
        String label = wired ? "wired" : "wireless";
        RouteState r = initDistanceFixture(wired);
        expectDistance(errors, label + " fine exact", distUpdate(r, 95, null, -1, false), 67, null, 95);
        expectDistance(errors, label + " fine 97", distUpdate(r, -1, "97", 2, false), 0, null, 0);
        expectDistance(errors, label + " fine 115", distUpdate(r, -1, "115", 2, false), 0, null, 0);
        expectDistance(errors, label + " fine recovery", distUpdate(r, -1, "95", 2, false), 67, null, 95);

        r = initDistanceFixture(wired);
        expectDistance(errors, label + " fine pair", distUpdate(r, 95, "95", 2, false), 67, null, 95);
        checkCollect(errors, distUpdate(r, 95, null, -1, false).icon == 67, label + " fine pair exact-only");
        expectDistance(errors, label + " cross-unit rebound", distUpdate(r, -1, "0.1", 0, false), 0, null, 0);

        r = initDistanceFixture(wired);
        expectDistance(errors, label + " contradiction", distUpdate(r, 45, "0.9", 0, false), 67, 45, 45);
        checkCollect(errors, distUpdate(r, 45, null, -1, false).icon == 67, label + " contradiction exact-only");
        expectDistance(errors, label + " contradiction repeat", distUpdate(r, -1, "0.9", 0, false), 0, null, 0);
    }

    static void exactOnlyRoundedKmHeadroom() {
        List<String> errors = new ArrayList<String>();
        for (boolean wired : new boolean[]{false, true}) {
            for (boolean addressedOnly : new boolean[]{false, true}) {
                roundedKmRepeat(errors, wired, 80, "0.1", "0.2", addressedOnly);
                roundedKmRepeat(errors, wired, 280, "0.3", "0.4", addressedOnly);
            }
            exactFirstKm(errors, wired);
            roundedKmNegativeControls(errors, wired);
        }
        failIfErrors(errors);
        System.out.println("exact-only-rounded-km-headroom=ok");
    }

    static void fineDecimalKm(List<String> errors, boolean wired, boolean recoverInKm) {
        String label = "A " + (wired ? "wired" : "wireless") + (recoverInKm ? " km recovery" : " m recovery");
        RouteState r = initDistanceFixture(wired);
        expectDistance(errors, label + " exact", distUpdate(r, 95, null, -1, false), 67, null, 95);
        // Keep the literal precision: "0.10" and "0.1" are different inputs.
        for (String display : new String[]{"0.097", "0.115", "0.10"}) {
            expectDistance(errors, label + " rise " + display + "km", distUpdate(r, -1, display, 0, false), 0, null, 0);
        }
        if (recoverInKm) {
            DistOut recovery = distUpdate(r, -1, "0.095", 0, false);
            checkCollect(errors, recovery.icon == 67, label + " 0.095km icon=" + recovery.icon);
        } else {
            expectDistance(errors, label + " 95m", distUpdate(r, -1, "95", 2, false), 67, null, 95);
        }
    }

    static void fineStepdown(List<String> errors, boolean wired, boolean sparse, int start, int end, boolean coarseRise) {
        String label = (coarseRise ? "C " : "B ") + (wired ? "wired " : "wireless ")
                + (sparse ? "{0,10} " : "indexed ") + start + "->" + end;
        RouteState r = initDistanceFixture(wired);
        expectDistance(errors, label + " initial", distUpdate(r, start, Integer.toString(start), 2, false), 67, null, start);
        if (sparse) {
            int icon = sparseDistanceIcon(r, new Item(10, 6, end));
            checkCollect(errors, icon == 67, label + " exact icon=" + icon);
        } else {
            DistOut exact = distUpdate(r, end, null, -1, false);
            if (coarseRise) checkCollect(errors, exact.icon == 67, label + " exact icon=" + exact.icon);
            else expectDistance(errors, label + " exact", exact, 67, end, end);
        }
        if (coarseRise) {
            expectDistance(errors, label + " 0.1km", distUpdate(r, -1, "0.1", 0, false), 0, null, 0);
        } else {
            expectDistance(errors, label + " 90m", distUpdate(r, -1, "90", 2, false), 0, null, 0);
            expectDistance(errors, label + " 95m", distUpdate(r, -1, "95", 2, false), 0, null, 0);
        }
        expectDistance(errors, label + " recovery", distUpdate(r, -1, Integer.toString(end), 2, false), 67, null, end);
    }

    static void coarseDownwardControl(List<String> errors, boolean wired, boolean sparse) {
        String label = "D " + (wired ? "wired " : "wireless ") + (sparse ? "{0,10}" : "indexed");
        RouteState r = initDistanceFixture(wired);
        DistOut initial = distUpdate(r, 200, "0.2", 0, false);
        checkCollect(errors, initial.icon == 67, label + " initial icon=" + initial.icon);
        int exact = sparse ? sparseDistanceIcon(r, new Item(10, 6, 80)) : distUpdate(r, 80, null, -1, false).icon;
        checkCollect(errors, exact == 67, label + " exact icon=" + exact);
        for (int i = 1; i <= 2; i++) {
            DistOut rounded = distUpdate(r, -1, "0.1", 0, false);
            checkCollect(errors, rounded.icon == 67, label + " 0.1km packet=" + i + " icon=" + rounded.icon);
        }
        expectDistance(errors, label + " rebound", distUpdate(r, -1, "0.2", 0, false), 0, null, 0);
    }

    static void fineDecimalKmAndStepdownRebound() {
        List<String> errors = new ArrayList<String>();
        for (boolean wired : new boolean[]{false, true}) {
            fineDecimalKm(errors, wired, true);
            fineDecimalKm(errors, wired, false);
            for (boolean sparse : new boolean[]{false, true}) {
                fineStepdown(errors, wired, sparse, 95, 80, false);
                fineStepdown(errors, wired, sparse, 95, 70, true);
                fineStepdown(errors, wired, sparse, 120, 80, true);
                coarseDownwardControl(errors, wired, sparse);
            }
        }
        failIfErrors(errors);
        System.out.println("fine-decimal-km-and-stepdown-rebound=ok");
    }

    static void quarterMileRepeat(List<String> errors, boolean wired, int meters, String miles,
                                  String rise, boolean continuity, boolean sparse) {
        String label = "A " + (wired ? "wired " : "wireless ") + meters + "m "
                + (continuity ? (sparse ? "pair/{0,10}" : "pair/indexed") : "exact-first");
        RouteState r = initDistanceFixture(wired);
        Message first = new Message(new Item(0, 5, 1), new Item(10, 6, meters));
        if (continuity) {
            r.bb = miles;
            r.bc = 1;
            first = new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(13, 5, 7),
                    new Item(10, 6, meters), new Item(11, 10, miles), new Item(12, 8, 1));
        }
        // Register a real main write even for exact-first: a false rejection can now blank the cluster.
        int initial = approvedSnapshot(r, first);
        checkCollect(errors, initial == 67 && c.mains == 1 && c.lastIcon == 67 && c.clears == 0
                        && DanpungCpTurn.routeReceipt(s.ah) != null,
                label + " initial icon=" + initial + " writes=" + c.mains + " clears=" + c.clears);
        if (continuity) {
            int exact = sparse ? sparseDistanceIcon(r, new Item(10, 6, meters)) : distUpdate(r, meters, null, -1, false).icon;
            checkCollect(errors, exact == 67 && c.clears == 0 && miles.equals(r.bb) && r.bc == 1,
                    label + " exact-only icon=" + exact + " clears=" + c.clears);
        }
        for (int i = 1; i <= 2; i++) {
            int icon = distUpdate(r, -1, miles, 1, false).icon;
            checkCollect(errors, icon == 67 && c.lastIcon == 67 && c.clears == 0,
                    label + " " + miles + "mi repeat=" + i + " icon=" + icon + " clears=" + c.clears);
        }
        expectDistance(errors, label + " rise " + rise + "mi", distUpdate(r, -1, rise, 1, false), 0, null, 0);
    }

    static void roundingControl(List<String> errors, boolean wired, int meters, String display, int unit, boolean valid) {
        RouteState r = initDistanceFixture(wired);
        String label = "A " + (wired ? "wired " : "wireless ") + meters + "m->" + display + (unit == 1 ? "mi" : "km");
        expectDistance(errors, label + " exact", distUpdate(r, meters, null, -1, false), 67, null, meters);
        int icon = distUpdate(r, -1, display, unit, false).icon;
        checkCollect(errors, icon == (valid ? 67 : 0), label + " icon=" + icon);
        if (valid) expectDistance(errors, label + " next 0.2mi", distUpdate(r, -1, "0.2", 1, false), 0, null, 0);
    }

    static void sameIndexTripChange(List<String> errors, boolean wired, boolean sparse, boolean atomic) {
        RouteState r = initDistanceFixture(wired);
        String label = "B " + (wired ? "wired " : "wireless ") + (atomic ? "atomic" : sparse ? "{0,10}" : "indexed");
        expectDistance(errors, label + " initial", distUpdate(r, 95, "95", 2, false), 67, null, 95);
        advance(3000);
        int exact;
        if (atomic) {
            exact = distUpdate(r, 280, "0.3", 0, false).icon;
            checkCollect(errors, exact == 67, label + " 280m/0.3km icon=" + exact);
            exact = distUpdate(r, 180, null, -1, false).icon;
            checkCollect(errors, exact == 67, label + " 180m icon=" + exact);
            int rounded = distUpdate(r, -1, "0.2", 0, false).icon;
            checkCollect(errors, rounded == 67, label + " 180m->0.2km icon=" + rounded);
            expectDistance(errors, label + " rebound", distUpdate(r, -1, "0.3", 0, false), 0, null, 0);
        } else {
            exact = sparse ? sparseDistanceIcon(r, new Item(10, 6, 280)) : distUpdate(r, 280, null, -1, false).icon;
            checkCollect(errors, exact == 67, label + " 280m icon=" + exact);
            for (int i = 1; i <= 2; i++) {
                int rounded = distUpdate(r, -1, "0.3", 0, false).icon;
                checkCollect(errors, rounded == 67, label + " 280m->0.3km repeat=" + i + " icon=" + rounded);
            }
            expectDistance(errors, label + " rebound", distUpdate(r, -1, "0.4", 0, false), 0, null, 0);
        }
    }

    static void replacedTurnPair(List<String> errors, RouteState r, String label, String display, int expected) {
        // Mirror the OEM item 11/12 stores. parseRouteSnapshot reads the active maneuver's actual DM.
        r.bb = display;
        r.bc = 0;
        int icon = approvedSnapshot(r, new Message(new Item(0, 5, 1), new Item(11, 10, display), new Item(12, 8, 0)));
        checkCollect(errors, icon == expected && (expected == 0 || c.lastIcon == expected),
                label + " " + display + "km icon=" + icon + " cluster=" + c.lastIcon);
    }

    static void replacedTurnAndControls(List<String> errors, boolean wired) {
        String label = "B " + (wired ? "wired" : "wireless");
        RouteState r = initDistanceFixture(wired);
        approvedDetail(7, 2, 95);
        expectDistance(errors, label + " M1 right", distUpdate(r, 95, "95", 2, false), 67, null, 95);
        Object old = s.ah.Am.get(1).get(7);
        approvedDetail(7, 1, 80);
        int left = approvedSnapshot(r, new Message(new Item(0, 5, 1), new Item(10, 6, 80)));
        checkCollect(errors, r.bd[0] == 7 && old != s.ah.Am.get(1).get(7) && left == 70 && c.lastIcon == 70,
                label + " M2 left exact icon=" + left + " cluster=" + c.lastIcon);
        replacedTurnPair(errors, r, label + " M2 80m", "0.1", 70);
        replacedTurnPair(errors, r, label + " M2 rebound", "0.2", 0);

        r = initDistanceFixture(wired);
        expectDistance(errors, label + " jitter initial", distUpdate(r, 95, "95", 2, false), 67, null, 95);
        checkCollect(errors, distUpdate(r, 98, null, -1, false).icon == 67, label + " jitter 98m");
        expectDistance(errors, label + " jitter rebound", distUpdate(r, -1, "0.1", 0, false), 0, null, 0);
        r = initDistanceFixture(wired);
        checkCollect(errors, distUpdate(r, 200, "0.2", 0, false).icon == 67, label + " coarse initial");
        expectDistance(errors, label + " fine history", distUpdate(r, -1, "90", 2, false), 67, null, 90);
        checkCollect(errors, distUpdate(r, 80, null, -1, false).icon == 67, label + " fine history 80m");
        expectDistance(errors, label + " fine history rebound", distUpdate(r, -1, "0.1", 0, false), 0, null, 0);
    }

    static void quarterMileAndSameIndexReroute() {
        List<String> errors = new ArrayList<String>();
        for (boolean wired : new boolean[]{false, true}) {
            quarterMileRepeat(errors, wired, 390, "0.25", "0.5", false, false);
            quarterMileRepeat(errors, wired, 1195, "0.75", "1", false, false);
            for (boolean sparse : new boolean[]{false, true}) {
                quarterMileRepeat(errors, wired, 390, "0.25", "0.5", true, sparse);
                quarterMileRepeat(errors, wired, 1195, "0.75", "1", true, sparse);
                sameIndexTripChange(errors, wired, sparse, false);
            }
            roundingControl(errors, wired, 120, "0.1", 1, true);
            roundingControl(errors, wired, 320, "0.25", 1, false);
            roundingControl(errors, wired, 72, "0.1", 1, false);
            roundingControl(errors, wired, 95, "0.06", 1, false);
            roundingControl(errors, wired, 95, "0.061", 1, false);
            roundingControl(errors, wired, 795, "0.50", 1, false);
            roundingControl(errors, wired, 80, "1", 0, false);
            sameIndexTripChange(errors, wired, false, true);
            replacedTurnAndControls(errors, wired);
        }
        failIfErrors(errors);
        System.out.println("quarter-mile-and-same-index-reroute=ok");
    }

    static RouteState startRerouteHistory(List<String> errors, String label, boolean wired,
                                          int meters, String display, int unit) {
        RouteState r = initDistanceFixture(wired);
        approvedDetail(7, 2, meters);
        r.bb = display;
        r.bc = unit;
        int icon = approvedSnapshot(r, new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(13, 5, 7),
                new Item(10, 6, meters), new Item(11, 10, display), new Item(12, 8, unit)));
        checkCollect(errors, icon == 67 && c.lastIcon == 67 && c.mains == 1 && c.clears == 0
                && DanpungCpTurn.routeReceipt(s.ah) != null, label + " initial icon=" + icon + " clears=" + c.clears);
        return r;
    }

    static void rerouteDisplay(List<String> errors, String label, RouteState r, String display,
                               int unit, int expected, boolean requireUninterrupted) {
        // The OEM parser stores fields 11/12 before projecting the current maneuver.
        r.bb = display;
        r.bc = unit;
        int icon = approvedSnapshot(r, new Message(new Item(0, 5, 1), new Item(11, 10, display), new Item(12, 8, unit)));
        checkCollect(errors, icon == expected && (expected == 0 || c.lastIcon == expected)
                        && (!requireUninterrupted || c.clears == 0),
                label + " display=" + display + " unit=" + unit + " expected=" + expected
                        + " icon=" + icon + " clears=" + c.clears);
    }

    static void priorRoundedReroute(List<String> errors, boolean wired, boolean sparse, int prior, int meters,
                                    String next, int unit, int repeats, String rise) {
        String label = "A " + (wired ? "wired " : "wireless ") + (sparse ? "{0,10} " : "indexed ")
                + prior + "m->" + meters + "m";
        RouteState r = startRerouteHistory(errors, label, wired, prior, "0.1", 0);
        if (prior != meters) advance(3000);
        int icon = sparse ? sparseDistanceIcon(r, new Item(10, 6, meters)) : distUpdate(r, meters, null, -1, false).icon;
        checkCollect(errors, icon == 67 && c.clears == 0, label + " exact icon=" + icon + " clears=" + c.clears);
        if (rise != null) {
            for (int i = 1; i <= repeats; i++) rerouteDisplay(errors, label + " #" + i, r, next, unit, 67, true);
            rerouteDisplay(errors, label, r, rise, unit, 0, false);
        } else {
            for (int i = 1; i <= repeats; i++) rerouteDisplay(errors, label + " #" + i, r, "90", 2, 0, false);
            if (prior == meters) rerouteDisplay(errors, label, r, "0.1", 0, 67, false);
            rerouteDisplay(errors, label, r, "80", 2, 67, false);
        }
    }

    static void duplicateTurnHistory(List<String> errors, boolean wired, int prior, int leg) {
        String label = "B " + (wired ? "wired " : "wireless ") + prior + "m->" + leg + "m";
        boolean coarse = prior == 200;
        RouteState r = startRerouteHistory(errors, label, wired, prior, coarse ? "0.2" : String.valueOf(prior),
                coarse ? 0 : 2);
        if (coarse) rerouteDisplay(errors, label, r, "90", 2, 67, false);
        approvedDetail(7, 2, leg);
        if (leg != prior) {
            int icon = approvedSnapshot(r, new Message(new Item(0, 5, 1), new Item(10, 6, leg)));
            checkCollect(errors, icon == 67, label + " exact icon=" + icon);
        }
        rerouteDisplay(errors, label, r, leg == prior ? "0.2" : "0.1", 0, 0, false);
        rerouteDisplay(errors, label, r, leg == prior ? "90" : String.valueOf(leg), 2, 67, false);
    }

    static void updateRightLegInPlace(ManeuverState existing, int meters) {
        String display = String.valueOf(meters);
        Message msg = new Message(new Item(0, 5, 1), new Item(1, 5, 7), new Item(3, 8, 2),
                new Item(5, 6, meters), new Item(6, 10, display), new Item(7, 8, 2),
                new Item(8, 8, 0), new Item(9, 8, 0), new Item(11, 1, 90));
        DanpungCpRoute.maneuver(msg);
        DanpungProjectionOwner.maneuverInput(q, s.ah, msg, envelope());
        check(DanpungProjectionOwner.maneuverApproved(s.ah, msg), "in-place detail setup rejected");
        DanpungCpTurn.beforeManeuver(s.ah, msg);
        existing.DO = meters;
        existing.DP = display;
        existing.DQ = 2;
        DanpungCpStandard.rawLeg(existing, meters);
        DanpungCpStandard.rawAngle(existing, 90);
        DanpungCpTurn.afterManeuver(s.ah, msg);
    }

    static void displayOnlyAfterDetail(List<String> errors, boolean wired, boolean inPlace) {
        String label = "C " + (wired ? "wired " : "wireless ") + (inPlace ? "in-place right" : "new left");
        RouteState r = startRerouteHistory(errors, label, wired, 95, "95", 2);
        ManeuverState original = (ManeuverState)s.ah.Am.get(1).get(7);
        if (inPlace) updateRightLegInPlace(original, 280);
        else approvedDetail(7, 1, 280);
        ManeuverState active = (ManeuverState)s.ah.Am.get(1).get(7);
        checkCollect(errors, (active == original) == inPlace && active.DM == (inPlace ? 2 : 1) && active.DO == 280,
                label + " maneuver identity or fields");
        int expected = inPlace ? 67 : 70;
        rerouteDisplay(errors, label + " #1", r, "0.3", 0, expected, true);
        rerouteDisplay(errors, label + " #2", r, "0.3", 0, expected, true);
        rerouteDisplay(errors, label, r, "0.4", 0, 0, false);
    }

    static void reroutePriorRoundedAndInplaceManeuver() {
        List<String> errors = new ArrayList<String>();
        for (boolean wired : new boolean[]{false, true}) {
            for (boolean sparse : new boolean[]{false, true}) {
                priorRoundedReroute(errors, wired, sparse, 80, 154, "0.2", 0, 2, "0.3");
                priorRoundedReroute(errors, wired, sparse, 80, 140, "0.1", 1, 2, "0.2");
                priorRoundedReroute(errors, wired, sparse, 140, 150, "0.2", 0, 1, "0.3");
                priorRoundedReroute(errors, wired, sparse, 60, 80, null, 2, 2, null);
                priorRoundedReroute(errors, wired, sparse, 80, 80, null, 2, 1, null);
            }
            duplicateTurnHistory(errors, wired, 80, 79);
            duplicateTurnHistory(errors, wired, 95, 80);
            duplicateTurnHistory(errors, wired, 200, 80);
            duplicateTurnHistory(errors, wired, 200, 200);
            displayOnlyAfterDetail(errors, wired, false);
            displayOnlyAfterDetail(errors, wired, true);
        }
        failIfErrors(errors);
        System.out.println("reroute-prior-rounded-and-inplace-maneuver=ok");
    }

    static void jitterRightLeg(List<String> errors, String label, boolean inPlace, int meters) {
        ManeuverState before = (ManeuverState)s.ah.Am.get(1).get(7);
        if (inPlace) updateRightLegInPlace(before, meters);
        else approvedDetail(7, 2, meters);
        ManeuverState after = (ManeuverState)s.ah.Am.get(1).get(7);
        checkCollect(errors, (before == after) == inPlace && after.DM == 2 && after.DO == meters,
                label + " detail identity or DO=" + meters);
    }

    static void midLegJitter(List<String> errors, boolean wired, boolean inPlace, int firstLeg, boolean exact80) {
        boolean twoStep = firstLeg == 185;
        String label = (twoStep ? "C " : exact80 ? "B " : "A ") + (wired ? "wired " : "wireless ")
                + (inPlace ? "in-place " : "new-object ") + "200->" + firstLeg + (twoStep ? "->201" : "");
        RouteState r = startRerouteHistory(errors, label, wired, 200, "0.2", 0);
        rerouteDisplay(errors, label + " approach", r, "90", 2, 67, true);
        jitterRightLeg(errors, label, inPlace, firstLeg);
        if (exact80) {
            int icon = approvedSnapshot(r, new Message(new Item(0, 5, 1), new Item(10, 6, 80)));
            checkCollect(errors, icon == 67 && c.clears == 0, label + " exact 80m icon=" + icon + " clears=" + c.clears);
        }
        if (twoStep) jitterRightLeg(errors, label, inPlace, 201);
        checkCollect(errors, c.lastIcon == 67 && c.clears == 0, label + " before rebound icon=" + c.lastIcon
                + " clears=" + c.clears);
        String rebound = exact80 ? "0.1" : "0.2";
        rerouteDisplay(errors, label + " rebound #1", r, rebound, 0, 0, false);
        if (!twoStep) {
            checkCollect(errors, c.clears == 1, label + " first rebound expected clears=1 actual=" + c.clears);
            rerouteDisplay(errors, label + " rebound #2", r, rebound, 0, 0, false);
        }
        rerouteDisplay(errors, label + " recovery", r, exact80 ? "80" : "90", 2, 67, false);
    }

    static void midLegManeuverJitterBound() {
        List<String> errors = new ArrayList<String>();
        for (boolean wired : new boolean[]{false, true}) {
            for (boolean inPlace : new boolean[]{false, true}) {
                for (int leg : new int[]{199, 201}) {
                    midLegJitter(errors, wired, inPlace, leg, false);
                    midLegJitter(errors, wired, inPlace, leg, true);
                }
                midLegJitter(errors, wired, inPlace, 185, true);
                // D uses the same real 95m -> 280m reroutes as the display-only detail regression.
                List<String> controlErrors = new ArrayList<String>();
                displayOnlyAfterDetail(controlErrors, wired, inPlace);
                for (String error : controlErrors) errors.add("D control " + error);
            }
        }
        failIfErrors(errors);
        System.out.println("mid-leg-maneuver-jitter-bound=ok");
    }

    static void peakSnapshot(List<String> errors, String label, RouteState r, int meters, String display, int unit) {
        r.bb = display;
        r.bc = unit;
        int icon = approvedSnapshot(r, new Message(new Item(0, 5, 1), new Item(1, 8, 1), new Item(13, 5, 7),
                new Item(10, 6, meters), new Item(11, 10, display), new Item(12, 8, unit)));
        checkCollect(errors, icon == 67 && c.lastIcon == 67 && c.clears == 0 && DanpungCpTurn.routeReceipt(s.ah) != null,
                label + " snapshot " + meters + "m icon=" + icon + " clears=" + c.clears);
    }

    static void peakExact80(List<String> errors, String label, RouteState r) {
        int icon = approvedSnapshot(r, new Message(new Item(0, 5, 1), new Item(10, 6, 80)));
        checkCollect(errors, icon == 67 && c.clears == 0, label + " exact 80m icon=" + icon + " clears=" + c.clears);
    }

    // Parse an approved 0x5202 into either a replacement or the existing index-7 object.
    // Omit all three optional leg-distance fields for the initial lengthless maneuver.
    static void peakDetail(List<String> errors, String label, boolean inPlace, int dm, int meters) {
        ManeuverState before = (ManeuverState)s.ah.Am.get(1).get(7);
        int angle = dm == 1 ? -90 : 90;
        List<Item> fields = new ArrayList<Item>(Arrays.asList(new Item(0, 5, 1), new Item(1, 5, 7), new Item(3, 8, dm)));
        if (meters > 0) {
            fields.add(new Item(5, 6, meters));
            fields.add(new Item(6, 10, String.valueOf(meters)));
            fields.add(new Item(7, 8, 2));
        }
        fields.add(new Item(8, 8, 0));
        fields.add(new Item(9, 8, 0));
        fields.add(new Item(11, 1, angle));
        Message msg = new Message(fields.toArray(new Item[0]));
        DanpungCpRoute.maneuver(msg);
        DanpungProjectionOwner.maneuverInput(q, s.ah, msg, envelope());
        boolean approved = DanpungProjectionOwner.maneuverApproved(s.ah, msg);
        checkCollect(errors, approved, label + " rejected detail DM=" + dm + " DO=" + meters);
        if (!approved) {
            DanpungProjectionOwner.clearManeuverMessageToken(s.ah, msg);
            return;
        }
        DanpungCpTurn.beforeManeuver(s.ah, msg);
        ManeuverState m = inPlace ? before : new ManeuverState();
        m.DK = 7;
        m.DM = dm;
        m.DU = angle;
        if (meters > 0) {
            m.DO = meters;
            m.DP = String.valueOf(meters);
            m.DQ = 2;
            DanpungCpStandard.rawLeg(m, meters);
        }
        if (!inPlace) s.ah.Am.get(1).put(7, m);
        DanpungCpStandard.rawAngle(m, angle);
        DanpungCpTurn.afterManeuver(s.ah, msg);
        checkCollect(errors, s.ah.Am.get(1).get(7) == m && (m == before) == inPlace && m.DM == dm && m.DO == meters,
                label + " detail object or fields DM=" + dm + " DO=" + meters);
    }

    static void peakRebound(List<String> errors, String label, RouteState r, boolean exact80, boolean repeat, int recoveryIcon) {
        String rebound = exact80 ? "0.1" : "0.2";
        checkCollect(errors, c.clears == 0, label + " already cleared before rebound");
        rerouteDisplay(errors, label + " first rebound", r, rebound, 0, 0, false);
        checkCollect(errors, c.clears == 1, label + " first rebound expected clears=1 actual=" + c.clears);
        if (repeat) rerouteDisplay(errors, label + " repeated rebound", r, rebound, 0, 0, false);
        rerouteDisplay(errors, label + " recovery", r, exact80 ? "80" : "90", 2, recoveryIcon, false);
    }

    enum CompanionOrder { DIRECT, EXACT_80, JITTER_199, DELAYED_RIGHT, DELAYED_LEFT }

    static void smallerOldLeg(List<String> errors, String transport, boolean wired, boolean inPlace, CompanionOrder order) {
        String label = "A " + transport + " " + order;
        RouteState r = startRerouteHistory(errors, label, wired, 95, "95", 2);
        advance(3000);
        peakSnapshot(errors, label, r, 200, "0.2", 0);
        boolean delayed = order == CompanionOrder.DELAYED_RIGHT || order == CompanionOrder.DELAYED_LEFT;
        int dm = order == CompanionOrder.DELAYED_LEFT ? 1 : 2;
        if (!delayed) peakDetail(errors, label, inPlace, dm, 200);
        rerouteDisplay(errors, label + " approach", r, "90", 2, 67, true);
        if (delayed) peakDetail(errors, label, inPlace, dm, 200);
        if (order == CompanionOrder.JITTER_199) peakDetail(errors, label, inPlace, 2, 199);
        boolean exact80 = order == CompanionOrder.EXACT_80;
        if (exact80) peakExact80(errors, label, r);
        peakRebound(errors, label, r, exact80, !delayed, dm == 1 ? 70 : 67);
    }

    static void largerOldLeg(List<String> errors, String transport, boolean wired, boolean inPlace, int companion) {
        String label = "B " + transport + " 500->" + companion + "->280";
        RouteState r = startRerouteHistory(errors, label, wired, 500, "0.5", 0);
        rerouteDisplay(errors, label, r, "60", 2, 67, true);
        advance(3000);
        if (companion == 95) peakSnapshot(errors, label, r, 95, "95", 2);
        else peakSnapshot(errors, label, r, 200, "0.2", 0);
        peakDetail(errors, label, inPlace, 2, companion);
        if (companion == 200) rerouteDisplay(errors, label, r, "90", 2, 67, true);
        peakDetail(errors, label, inPlace, 2, 280);
        rerouteDisplay(errors, label + " #1", r, "0.3", 0, 67, true);
        rerouteDisplay(errors, label + " #2", r, "0.3", 0, 67, true);
        rerouteDisplay(errors, label, r, "0.4", 0, 0, false);
    }

    static void peakBoundary(List<String> errors, String transport, boolean wired, boolean inPlace, int leg) {
        String label = "D " + transport + (leg == 215 ? " 200->215" : " 200->185->201");
        RouteState r = startRerouteHistory(errors, label, wired, 200, "0.2", 0);
        rerouteDisplay(errors, label, r, "90", 2, 67, true);
        peakDetail(errors, label, inPlace, 2, leg);
        if (leg == 185) {
            peakExact80(errors, label, r);
            peakDetail(errors, label, inPlace, 2, 201);
        }
        rerouteDisplay(errors, label, r, "0.2", 0, 0, false);
    }

    static void reroute5201Before5202AndPeakBound() {
        List<String> errors = new ArrayList<String>();
        for (boolean wired : new boolean[]{false, true}) {
            for (boolean inPlace : new boolean[]{false, true}) {
                String transport = (wired ? "wired " : "wireless ") + (inPlace ? "in-place" : "new-object");
                for (CompanionOrder order : CompanionOrder.values()) smallerOldLeg(errors, transport, wired, inPlace, order);
                largerOldLeg(errors, transport, wired, inPlace, 95);
                largerOldLeg(errors, transport, wired, inPlace, 200);

                String label = "C " + transport + " omitted DO";
                RouteState r = initDistanceFixture(wired);
                peakDetail(errors, label, inPlace, 2, 0);
                peakSnapshot(errors, label, r, 200, "0.2", 0);
                rerouteDisplay(errors, label, r, "90", 2, 67, true);
                peakDetail(errors, label, inPlace, 2, 199);
                peakRebound(errors, label, r, false, true, 67);

                peakBoundary(errors, transport, wired, inPlace, 215);
                peakBoundary(errors, transport, wired, inPlace, 185);
            }
        }
        failIfErrors(errors);
        System.out.println("reroute-5201-before-5202-and-peak-bound=ok");
    }

    private static int arrivalFrame(RouteState r, int state, boolean emit) {
        r.aR = state;
        Message msg = new Message(new Item(0, 5, 1), new Item(1, 8, state), new Item(13, 5, 7),
                new Item(10, 6, state == 2 ? 0 : 19));
        input(msg);
        DanpungCpStandard.routeBegin(r);
        r.ba = state == 2 ? 0 : 19;
        DanpungCpStandard.rawDistance(r, r.ba);
        int icon = DanpungCpTurn.projection(s.ah, 1, r, 112);
        int[] shape = icon == 0 ? null : DanpungCpTurn.format(s.ah, 1, r, icon);
        if (emit && shape != null) {
            c.updateTBTInfo(shape[0], 0, 0, r.ba, 0, 0, 0, 0, 0);
            DanpungCpTurn.sent(s.ah, 1, r, icon, shape);
            DanpungProjectionOwner.routeWritten(s.ah);
        }
        DanpungCpTurn.routeUpdated(s.ah, msg);
        return shape == null ? 0 : shape[0];
    }

    private static void destinationWrite(RouteState r, int type, int meters, int total, boolean send) {
        ((ManeuverState)s.ah.Am.get(1).get(7)).DM = type;
        r.aR = 1;
        ArrayList<Item> items = new ArrayList<Item>();
        items.add(new Item(0, 5, 1));
        items.add(new Item(1, 8, 1));
        items.add(new Item(13, 5, 7));
        items.add(new Item(10, 6, meters));
        if (total >= 0) items.add(new Item(7, 6, total));
        Message msg = new Message(items.toArray(new Item[0]));
        input(msg);
        DanpungCpStandard.routeBegin(r);
        r.ba = meters;
        DanpungCpStandard.rawDistance(r, meters);
        if (total >= 0) {
            r.aX = total;
            DanpungCpStandard.rawTrip(r, total);
        }
        int icon = DanpungCpTurn.projection(s.ah, 1, r, 112);
        int[] shape = DanpungCpTurn.format(s.ah, 1, r, icon);
        if (send) {
            check(shape != null, "destination shape");
            c.updateTBTInfo(shape[0], 0, 0, meters, 0, 0, 0, 0, 0);
            DanpungCpTurn.sent(s.ah, 1, r, icon, shape);
            DanpungProjectionOwner.routeWritten(s.ah);
        }
        DanpungCpTurn.routeUpdated(s.ah, msg);
    }

    static void destinationEnd() throws Exception {
        java.lang.reflect.Field application = Class.forName("kr.danpung.DanpungTrapBar").getDeclaredField("application");
        application.setAccessible(true);
        android.content.Context app = new android.content.Context();
        application.set(null, app);
        for (boolean wired : new boolean[]{false, true}) {
            for (int mode = 0; mode < 23; mode++) {
                if (wired && mode == 10) continue; // wireless watchdog only
                RouteState r = initDistanceFixture(wired);
                String tag = "CP inactive wired=" + wired + " mode=" + mode;
                SystemProperties.set("persist.danpung.arrival", mode == 3 ? "0" : "1");
                int step = mode == 1 ? 44 : mode == 17 ? 0 : 7;
                int total = mode == 1 ? 32 : mode == 2 ? -1 : mode == 6 ? 61 : mode == 17 ? 0 : 10;
                int kind = mode == 4 ? 1 : mode == 1 ? 24 : mode == 2 ? 25 : 12;
                destinationWrite(r, kind, step, total, mode != 5);
                if (mode == 7) advance(2501);
                if (mode == 2 || mode == 10 || mode == 16) extras();
                if (mode == 13) DanpungMainOwner.sent(DanpungMainOwner.AA);
                if (mode == 15) SystemProperties.set("sys.danpung.accgen", "13");
                app.broadcasts.clear();
                Message end = new Message(mode == 9 ? 2 : 1, 1, 8, 0);
                if (mode == 11) end = new Message(new Item(0, 5, 1), new Item(1, 8, 0), new Item(1, 8, 0));
                if (mode == 18) end = new Message(new Item(0, 5, 1), new Item(1, 8, 0), new Item(7, 6, 500));
                if (mode != 8) input(end);
                if (mode == 12) DanpungCpTurn.sessionCreated();
                if (mode == 14) c.failures = 8;
                if (mode == 22) DanpungCpTurn.reset(s.ah);
                if (mode != 10) DanpungCpTurn.release(s.ah);
                DanpungCpTurn.routeUpdated(s.ah, end);
                advance(1);
                boolean expect = mode <= 2 || mode == 10 || mode == 16 || mode == 17 || mode >= 19 && mode <= 21;
                List<android.content.Intent> arrivals = new ArrayList<android.content.Intent>();
                for (android.content.Intent intent : app.broadcasts)
                    if ("kr.danpung.action.ARRIVAL".equals(intent.getAction())) arrivals.add(intent);
                check(arrivals.size() == (expect ? 1 : 0), tag + " arrival count=" + arrivals.size());
                if (!expect) continue;
                android.content.Intent event = arrivals.get(0);
                String token = event.getStringExtra("receipt");
                check(event.getIntExtra("role", -1) == 2 && event.getIntExtra("v", -1) == 3
                        && event.getIntExtra("meters", -1) == Math.max(step, total)
                        && event.getIntExtra("display", -1) == step
                        && event.getIntExtra("symbol", -1) == (kind == 24 ? 114 : kind == 25 ? 113 : 112)
                        && token.endsWith(";0") && token.equals(SystemProperties.get("sys.danpung.main"))
                        && token.equals(SystemProperties.get("sys.danpung.arrive")), tag + " handover identity");
                DanpungCpTurn.release(s.ah);
                check(token.equals(SystemProperties.get("sys.danpung.main")), tag + " duplicate clear");
                if (mode == 16) input(new Message(1,1,8,1));
                if (mode == 19) DanpungCpTurn.sessionCreated();
                if (mode == 20) { DanpungCpTurn.guidanceMode(Flag.DISABLE); DanpungCpTurn.guidanceMode(Flag.ENABLE); }
                if (mode == 21) DanpungProjectionOwner.finalized(OwnerRegressionSuite.cp,wired?0:1);
                if (mode == 16 || mode >= 19)
                    check(!token.equals(SystemProperties.get("sys.danpung.arrive")), tag + " stale arrival");
            }
        }
        for (boolean wired : new boolean[]{false, true}) {
            for (int mode = 0; mode < 12; mode++) {
                RouteState r = initDistanceFixture(wired);
                SystemProperties.set("persist.danpung.arrival", "1");
                destinationWrite(r, 12, 26, 39, true);
                extras();
                app.broadcasts.clear();
                if (mode != 8) DanpungCpTurn.guidanceMode(Flag.DISABLE);
                if (!wired) DanpungProjectionOwner.routeStopped(s);
                if (mode != 9) DanpungCpTurn.release(s.ah);
                check(app.broadcasts.isEmpty(), "DISABLE alone must never infer arrival");
                if (mode == 2) DanpungCpTurn.reset(s.ah);
                if (mode == 3) DanpungMainOwner.sent(DanpungMainOwner.AA);
                if (mode == 4) DanpungProjectionOwner.finalized(OwnerRegressionSuite.cp, wired ? 0 : 1);
                if (mode == 5) DanpungCpTurn.sessionCreated();
                if (mode == 6) DanpungCpTurn.guidanceMode(Flag.ENABLE);
                if (mode == 10 && !wired) DanpungProjectionOwner.routeRequest(s,s.ac,components(),true,false);
                advance(mode == 1 ? 501 : 80);
                Message end = new Message(new Item(0,5,mode == 7 ? 2 : 1), new Item(1,8,0),
                        new Item(15,9,0), new Item(18,9,0),new Item(19,10,""), new Item(20,9,0));
                input(end);
                if (!wired) check(!DanpungProjectionOwner.routeApproved(s.ah,end), "no subscription revival");
                if (mode == 9) DanpungCpTurn.release(s.ah);
                if (mode == 11) { input(end); DanpungCpTurn.release(s.ah); }
                int count = 0;
                for (android.content.Intent item : app.broadcasts) if ("kr.danpung.action.ARRIVAL".equals(item.getAction())) {
                    count++;
                    check(item.getIntExtra("meters",-1)==39 && item.getIntExtra("display",-1)==26,"field pair");
                }
                boolean expected = mode==0 || mode==8 || mode==9 || mode==11 || mode==10 && wired;
                check(count==(expected?1:0), "Cp late end " + wired + "/" + mode + " count=" + count);
                check(!expected || !SystemProperties.get("sys.danpung.arrive").isEmpty(), "late clear identity");
            }
        }
        System.out.println("destination-end=ok");
    }

    static void explicitArrival() {
        for (boolean wired : new boolean[]{false, true}) {
            for (int mode = 0; mode < 14; mode++) {
                RouteState r = initDistanceFixture(wired);
                ((ManeuverState)s.ah.Am.get(1).get(7)).DM = 12;
                SystemProperties.set("persist.danpung.arrival", mode == 0 ? "0" : "1");
                String tag = "CP arrived wired=" + wired + " mode=" + mode;
                if (mode == 9) {
                    check(arrivalFrame(r, 1, true) == 112 && arrivalFrame(r, 1, true) == 112, tag + " early icon");
                    advance(3050);
                    check(c.clears == 0, tag + " no actual arrival");
                    continue;
                }
                if (mode == 10) {
                    // The stored state may still be Arrived, but this is an ordinary distance packet.
                    r.aR = 2;
                    Message m = new Message(new Item(0, 5, 1), new Item(13, 5, 7), new Item(10, 6, 19));
                    input(m);
                    DanpungCpStandard.routeBegin(r);
                    r.ba = 19;
                    DanpungCpStandard.rawDistance(r, r.ba);
                    check(DanpungCpTurn.projection(s.ah, 1, r, 112) == 0, tag + " sticky state");
                    DanpungCpTurn.routeUpdated(s.ah, m);
                    continue;
                }
                if (mode == 8) q.rejectDelayed = true;
                check(arrivalFrame(r, 2, mode != 7) == 3, tag + " symbol");
                advance(1200);
                if (mode == 2) check(arrivalFrame(r, 2, true) == 0, tag + " duplicate");
                if (mode == 3) write(95);
                if (mode == 4) DanpungMainOwner.sent(DanpungMainOwner.AA);
                if (mode == 5) DanpungCpTurn.sessionCreated();
                if (mode == 6) DanpungCpTurn.release(s.ah);
                if (mode == 11) SystemProperties.set("sys.danpung.accgen", "2");
                if (mode == 12) DanpungCpTurn.reset(s.ah);
                if (mode == 13) {
                    r.aR = 1;
                    Message m = new Message(new Item(0, 5, 1), new Item(1, 8, 1),
                            new Item(13, 5, 7), new Item(10, 6, 90));
                    input(m);
                    DanpungCpStandard.routeBegin(r);
                    r.ba = 90;
                    DanpungCpStandard.rawDistance(r, r.ba);
                    DanpungCpTurn.routeUpdated(s.ah, m);
                    check(arrivalFrame(r, 2, true) == 3, tag + " new route without previous output");
                }
                int before = c.clears;
                advance(1799);
                check(c.clears == before, tag + " cleared early");
                advance(1);
                check(c.clears == before + (mode == 1 || mode == 2 ? 1 : 0), tag + " deadline");
                if (mode == 1 || mode == 2) {
                    check(arrivalFrame(r, 2, true) == 0 && c.lastIcon == 0, tag + " revived");
                    check(arrivalFrame(r, 1, true) == 112, tag + " new route");
                }
                advance(3100);
                if (mode == 3) check(c.meters == 95, tag + " wrong route cleared");
                if (mode == 13) check(c.clears == before + 1, tag + " missed second arrival");
                if (mode == 1 || mode == 2) check(c.lastIcon == 112 && c.clears == 1, tag + " second clear");
            }
        }
        System.out.println("explicit-arrival=ok");
    }

    // A separate clock drives real KitKat callbacks and the original
    // 50 + 10 s probe. No synthetic phone input is generated by the timer.
    private static Method vehicleSpeed;

    private static java.lang.reflect.Field access(Class<?> t, String name) throws Exception {
        java.lang.reflect.Field f = t.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
    private static void drive(int seconds, int kmh) throws Exception {
        for (int i = 0; i < seconds * 4; i++) {
            vehicleSpeed.invoke(null, kmh, ms + 250);
            advance(250);
        }
    }
    private static void tunnelEdge(int seq, int state) throws Exception {
        Class<?> t = Class.forName("kr.danpung.DanpungTunnel");
        android.content.BroadcastReceiver bus = (android.content.BroadcastReceiver)access(t, "projection").get(null);
        android.content.Intent event = new android.content.Intent("kr.danpung.action.TUNNEL_SAMPLE")
                .putExtra("v", 1).putExtra("side", 2).putExtra("gen", 0).putExtra("seq", seq)
                .putExtra("sent", ms).putExtra("epoch", 10000L).putExtra("at", ms).putExtra("state", state);
        bus.onReceive(null, event);
    }
    private static RouteState tunnelStart(boolean wired, int meters, int kmh) throws Exception {
        access(Class.forName("kr.danpung.DanpungTunnel"), "projection").set(null, null);
        RouteState r = initDistanceFixture(wired);
        SystemProperties.set("persist.danpung.tunnel", "1");
        access(kr.danpung.DanpungGuide.class, "handler").set(null, q);
        access(kr.danpung.DanpungGuide.class, "noHandler").setBoolean(null, false);
        access(DanpungStandard.class, "samplerRunning").setBoolean(null, true);
        vehicleSpeed = DanpungStandard.class.getDeclaredMethod("sample", Integer.TYPE, Long.TYPE);
        vehicleSpeed.setAccessible(true);
        vehicleSpeed.invoke(null, kmh, ms);
        approvedDetail(7, 2, meters);
        check(approvedSnapshot(r, indexedSnapshot(1, 7, meters)) == 67 && c.meters == meters, "initial main");
        tunnelEdge(1, 1);
        check(DanpungCpTurn.tunnelHolding(s.ah, DanpungCpTurn.routeReceipt(s.ah)), "no tunnel receipt " + wired);
        return r;
    }
    private static void tunnelMotion() throws Exception {
        for (boolean wired : new boolean[]{false, true}) {
            RouteState r = tunnelStart(wired, 850, 36);
            Object proof = DanpungCpTurn.routeReceipt(s.ah);
            drive(10, 36);
            check(c.meters == 750 && c.motionMeters == 750, "cluster + HUD " + c.meters + "/" + c.motionMeters);
            check(proof == DanpungCpTurn.routeReceipt(s.ah) && r.ba == 850 && cpGuidanceMeters(r) == 850,
                    "an estimate must not advance route evidence");
            drive(2, 0);
            int writes = c.mains;
            drive(905, 0);
            check(writes == c.mains && c.meters == 749 && c.clears == 0, "park beyond probe " + c.meters);
            if (!wired) check(s.ac.starts == 1 && s.ac.stops == 0, "still probe");
            drive(4, 36);
            check(c.meters == 710 && c.motionMeters == 710, "resume " + c.meters);
            DanpungMainOwner.sent(1);
            writes = c.mains;
            drive(3, 36);
            check(c.mains == writes && !DanpungCpTurn.tunnelHolding(s.ah, proof), "peer");
            r = tunnelStart(wired, 900, 36);
            drive(5, 36);
            check(approvedSnapshot(r, indexedSnapshot(1, 7, 700)) == 67, "same step");
            check(c.meters == 850 && r.ba == 700, "drifting exact distance " + c.meters);
            tunnelEdge(2, 0);
            drive(1, 36);
            approvedSnapshot(r, indexedSnapshot(1, 7, 680));
            check(c.meters == 840, "single exit jump");
            drive(1, 36);
            approvedSnapshot(r, indexedSnapshot(1, 7, 670));
            writes = c.mains;
            drive(1, 36);
            check(c.meters == 830 && c.mains == writes, "exit must not paint on a timer " + c.meters);
            approvedSnapshot(r, indexedSnapshot(1, 7, 660));
            check(c.meters == 740, "GPS smoothing " + c.meters);
            drive(1, 36);
            approvedSnapshot(r, indexedSnapshot(1, 7, 650));
            check(c.meters == 650, "GPS handover " + c.meters);
            approvedDetail(8, 2, 90);
            check(approvedSnapshot(r, indexedSnapshot(1, 8, 90)) == 67 && c.meters == 90, "new turn wins");
            tunnelEdge(3, 1);
            drive(3, 36);
            check(c.meters == 60, "new turn countdown " + c.meters);
            DanpungCpTurn.guidanceMode(Flag.DISABLE);
            writes = c.mains;
            drive(3, 36);
            check(writes == c.mains, "guidance disabled");
            r = tunnelStart(wired, 50, 36);
            DanpungCpTurn.tripSent(s.ah);
            Object trip = DanpungCpTurn.routeReceipt(s.ah);
            drive(6, 36);
            check(c.clears == 1 && c.meters == 0 && c.distanceClears == 1, "passage");
            drive(2, 36);
            check(c.clears == 1 && c.trips == 0 && trip == DanpungCpTurn.routeReceipt(s.ah),
                    "estimated passage must not erase overall trip");
            check(DanpungCpTurn.expireRoute(s.ah, trip, ALLOW_EXPIRY), "real route timeout");
            check(c.trips == 1 && c.clears == 1 && DanpungCpTurn.routeReceipt(s.ah) == null,
                    "expire retained trip exactly once");
        }
        RouteState r = tunnelStart(false, 860, 36);
        drive(51, 36);
        check(!stop(), "a stop after the recent-input window goes directly to release");
        drive(6, 36);
        check(c.clears == 1, "loss is not silence");
        tunnelStart(false, 860, 36);
        drive(2, 36);
        check(stop(), "recent stop retains the short OEM probe");
        drive(6, 36);
        check(c.clears == 1, "no extension on subscription loss");
        System.out.println("tunnel-motion=ok");
    }
    // Real ordering: final destination main and trip, Controller -> NA,
    // DISABLE / Stop / nS, then the terminal 0x5201 on the route queue.
    // Neither the release nor a transport Stop by itself proves arrival.
    private static void relinquishedOwner() throws Exception {
        // The controller can disappear after the first ownership check, while
        // the receiver is reading the OEM object. Nothing may renew that ticket.
        for(int i=0;i<3;i++){
            begin();
            final int change=i;
            Message packet=new Message();
            packet.onRead=new Runnable(){public void run(){
                if(change==1)s.ar=Mode.Accessory;
                if(change==2)s.ac=new Binder();
            }};
            input(packet);
            check(packet.onRead==null,"route packet was not sampled");
            check(DanpungProjectionOwner.routeApproved(s.ah,packet)==(i==0),
                  "route ownership changed during packet read "+i);
            DanpungProjectionOwner.clearRouteMessageToken(s.ah,packet);
        }
        android.content.Context app = new android.content.Context();
        access(Class.forName("kr.danpung.DanpungTrapBar"), "application").set(null, app);
        for (int scenario = 0; scenario < 18; scenario++) {
            RouteState r = initDistanceFixture(false);
            SystemProperties.set("persist.danpung.arrival", "1");
            destinationWrite(r, 12, 23, 35, true);
            extras();
            app.broadcasts.clear();
            advance(20);
            s.ar = scenario == 1 ? Mode.Accessory : Mode.NA;
            if (scenario != 2) DanpungCpTurn.guidanceMode(Flag.DISABLE);
            advance(20);
            if (scenario != 11 && scenario != 13) check(!stop(), "owner already relinquished");
            check(app.broadcasts.isEmpty(), "not from the stop alone");
            if (scenario == 3) s.ac = new Binder();
            if (scenario == 4) DanpungMainOwner.sent(1);
            if (scenario == 5) DanpungProjectionOwner.finalized(OwnerRegressionSuite.cp, 1);
            if (scenario == 6) DanpungCpTurn.guidanceMode(Flag.ENABLE);
            if (scenario == 7) DanpungCpTurn.sessionCreated();
            if (scenario == 8) SystemProperties.set("persist.danpung.arrival", "0");
            advance(scenario == 9 ? 501 : 40);
            Message end = new Message(new Item(0,5,scenario == 10 ? 2 : 1), new Item(1,8,scenario == 12 ? 1 : 0),
                    new Item(15,9,0), new Item(18,9,0),new Item(19,10,""), new Item(20,9,0));
            if (scenario == 14) end = new Message(new Item(1, 8, 0));
            if (scenario == 15) end = new Message(new Item(0, 5, 1), new Item(1, 8, 0), new Item(1, 8, 0));
            if (scenario == 16) s.ah = new Output();
            if (scenario == 17) q = new Handler();
            input(end);
            check(!DanpungProjectionOwner.routeApproved(s.ah, end), "no parser or subscription revival");
            if (scenario == 13) {
                check(app.broadcasts.isEmpty(), "no claim before nS");
                check(!stop(), "late nS");
            }
            input(end);
            List<android.content.Intent> matches = new ArrayList<android.content.Intent>();
            for (android.content.Intent msg : app.broadcasts)
                if ("kr.danpung.action.ARRIVAL".equals(msg.getAction())) matches.add(msg);
            check(matches.size() == (scenario == 0 || scenario == 13 ? 1 : 0), "NA terminal " + scenario + " count=" + matches.size());
            if (scenario != 0) continue;
            android.content.Intent msg = matches.get(0);
            check(msg.getIntExtra("meters",-1)==35 && msg.getIntExtra("display",-1)==23,
                    "retain the longer trip distance");
            check(msg.getStringExtra("receipt").equals(SystemProperties.get("sys.danpung.arrive")), "receipt");
            // Follow the real Navi consumer as well as the DiPO publisher.
            Class<?> arrival=Class.forName("kr.danpung.DanpungStockArrival");
            Method deliver = arrival.getDeclaredMethod("receive", android.content.Intent.class, Object.class);
            deliver.setAccessible(true);
            access(Class.forName("kr.danpung.DanpungLane"), "projForTest").set(null, Boolean.FALSE);
            access(kr.danpung.DanpungGuide.class, "handler").set(null, q);
            access(kr.danpung.DanpungGuide.class, "noHandler").setBoolean(null, false);
            access(DanpungStandard.class, "samplerRunning").setBoolean(null, true);
            vehicleSpeed = DanpungStandard.class.getDeclaredMethod("sample", Integer.TYPE, Long.TYPE);
            vehicleSpeed.setAccessible(true);
            Cluster navi = new Cluster();
            vehicleSpeed.invoke(null, 36, ms);
            deliver.invoke(null, msg, navi);
            check(navi.lastIcon == 112 && navi.meters == 23 && navi.motionMeters == 23, "restore both");
            int last = 23;
            for (int i = 1; i < 35; i++) {
                vehicleSpeed.invoke(null, 36, ms + 100);
                advance(100);
                check(navi.lastIcon == 112 && navi.meters <= last && navi.meters > 0
                        && navi.motionMeters == navi.meters, "monotonic HUD + cluster " + i);
                last = navi.meters;
            }
            check(last < 5, "approach");
            vehicleSpeed.invoke(null, 36, ms + 100);
            advance(100);
            check(navi.lastIcon == 3 && navi.meters == 0 && navi.distanceClears == 1, "arrival only after 35 m");
            advance(2999);
            check(navi.lastIcon == 3, "hold arrival for three seconds");
            advance(1);
            check(navi.clears == 1 && navi.lastIcon == 0, "yield to factory");
        }
        System.out.println("cp-owner-exit=ok");
    }
    public static void main(String[] unused) throws Exception {
        if (unused.length != 0 && "owner-exit".equals(unused[0])) { relinquishedOwner(); return; }
        if (unused.length != 0 && "tunnel-motion".equals(unused[0])) { tunnelMotion(); return; }
        if (unused.length != 0 && "arrival-r1".equals(unused[0])) { explicitArrival(); return; }
        if (unused.length != 0 && "destination-end".equals(unused[0])) { destinationEnd(); return; }
        if (unused.length != 0 && "held-turn-watchdog".equals(unused[0])) { heldTurnWatchdog(); return; }
        if (unused.length != 0 && "reroute-5201-before-5202-and-peak-bound".equals(unused[0])) {
            reroute5201Before5202AndPeakBound(); return;
        }
        if (unused.length != 0 && "mid-leg-maneuver-jitter-bound".equals(unused[0])) {
            midLegManeuverJitterBound(); return;
        }
        if (unused.length != 0 && "reroute-prior-rounded-and-inplace-maneuver".equals(unused[0])) {
            reroutePriorRoundedAndInplaceManeuver(); return;
        }
        if (unused.length != 0 && "quarter-mile-and-same-index-reroute".equals(unused[0])) {
            quarterMileAndSameIndexReroute(); return;
        }
        if (unused.length != 0 && "fine-decimal-km-and-stepdown-rebound".equals(unused[0])) {
            fineDecimalKmAndStepdownRebound(); return;
        }
        if (unused.length != 0 && "exact-only-rounded-km-headroom".equals(unused[0])) {
            exactOnlyRoundedKmHeadroom(); return;
        }
        if (unused.length != 0 && "kind0-same-distance-repeat".equals(unused[0])) {
            kindZeroSameDistanceRepeat(); return;
        }
        if (unused.length != 0 && "aux-items-mixed-lane-and-kind0-bound".equals(unused[0])) {
            auxItemsMixedLaneAndKindZeroBound(); return;
        }
        if (unused.length != 0 && "lane-strict-and-creep".equals(unused[0])) {
            laneStrictAndCreep(); return;
        }
        if (unused.length != 0 && "lane-passthrough-and-expiry-stamp".equals(unused[0])) {
            lanePassthroughAndExpiryStamp(); return;
        }
        if (unused.length != 0 && "wired-fence-and-rounding".equals(unused[0])) { wiredFenceAndRounding(); return; }
        if (unused.length != 0 && "detail-fence".equals(unused[0])) { detailFence(); return; }
        if (unused.length != 0 && "resend-and-burst-clear".equals(unused[0])) { resendAndBurstClear(); return; }
        if (unused.length != 0 && "journey-and-extra-distance".equals(unused[0])) { journeyAndExtraDistance(); return; }
        if(unused.length!=0 && "stopped".equals(unused[0])){stopBoundary();return;}
        if(unused.length!=0 && "late-maneuver".equals(unused[0])){lateManeuverDetail();return;}
        if(unused.length!=0 && "late-maneuver-ttl".equals(unused[0])){lateManeuverStaleTtlAndInitialProbe();return;}
        if(unused.length!=0 && "review-counterexamples".equals(unused[0])){reviewCounterexamples();return;}
        if(unused.length!=0 && "renewed-and-cached".equals(unused[0])){renewedTicketAndCachedManeuverGuard();return;}
        if(unused.length!=0 && "derived-leg-no-item10".equals(unused[0])){derivedLegNoItem10();return;}
        if(unused.length!=0 && "next-turn-stale-clear".equals(unused[0])){nextTurnStaleClear();return;}
        if(unused.length!=0 && "sub-leg-and-display".equals(unused[0])){subLegAndDisplay();return;}
        if(unused.length!=0 && "missing-detail-turn-clear".equals(unused[0])){missingDetailTurnClear();return;}
        if(unused.length!=0 && "partial-distance-unit".equals(unused[0])){partialDistanceAndUnit();return;}
        if(unused.length!=0 && "monotonic-and-initial-exact".equals(unused[0])){monotonicAndInitialExact();return;}
        if(unused.length!=0 && "single-packet-clear-and-same-index".equals(unused[0])){singlePacketClearAndSameIndex();return;}
        if(unused.length!=0 && "maneuver-envelope-order".equals(unused[0])){maneuverEnvelopeOrder();return;}
        begin(); DanpungCpTurn.tripSent(s.ah);
        advance(50000); check(c.meters==476 && s.ac.starts==1);
        advance(10000); check(c.meters==0 && c.clears==1 && c.trips==1);
        advance(352047); DanpungCpTurn.release(s.ah); check(c.clears==1 && c.trips==1 && s.ac.starts==1);
        begin(); advance(50000); input(); write(476);
        advance(10000); check(c.clears==0); advance(40000); input(); write(453);
        check(c.meters==453 && c.clears==0);
        for(int condition=0;condition<7;condition++){
            begin(); advance(50000);
            if(condition==0)s.ar=Mode.Accessory;
            if(condition==1)DanpungMainOwner.sent(DanpungMainOwner.AA);
            if(condition==2)SystemProperties.set("sys.danpung.main","damaged");
            if(condition==3)s.ah.Ak=new Cluster();
            if(condition==4)OwnerRegressionSuite.publishSession(OwnerRegressionSuite.B, OwnerRegressionSuite.IDB);
            if(condition==5)DanpungProjectionOwner.routeStopped(s);
            if(condition==6)s.ac=new Binder();
            advance(10000); check(c.meters==476 && c.clears==0);
        }
        begin(); advance(50000); c.failures=1; advance(10000); check(c.clears==0);
        advance(1000); check(c.clears==1);
        begin(); advance(50000); c.failures=2; advance(10000); advance(1000); advance(100000);
        check(c.clears==0 && c.meters==476 && s.ac.starts==1);
        begin(); DanpungCpTurn.tripSent(s.ah); advance(50000);
        c.afterTrip=AA_TAKES_OWNER;
        advance(10000); check(c.trips==1 && c.clears==0 && c.meters==476);
        begin(); advance(50000);
        // Lower-layer traffic or a malformed iAP2 message does not confirm the probe.
        DanpungProjectionOwner.routeInput(q,s.ah,null,envelope());
        DanpungProjectionOwner.routeInput(q,s.ah,new Object(),envelope());
        advance(10000); check(c.clears==1);
        begin(); advance(50000);
        DanpungProjectionOwner.routeInput(new Handler(),s.ah,new Message(),envelope());
        advance(10000); check(c.clears==1);
        begin(); advance(50000); input(); write(429);
        advance(10000); check(c.clears==0 && c.meters==429);
        begin(); advance(50000);
        // The old timer was dequeued just before a different phone took over.
        Runnable stale=q.queue.get(0).task;
        android.os.Message oldPacket=envelope();
        advance(1); OwnerRegressionSuite.publishSession(OwnerRegressionSuite.B, OwnerRegressionSuite.IDB);
        Object now=DanpungProjectionOwner.routeRequest(s,s.ac,new String[]{"RouteGuidanceComponent7"},true,false);
        check(!DanpungProjectionOwner.routeReply(now,true,false));
        DanpungProjectionOwner.routeInput(q,s.ah,new Message(),oldPacket);
        write(317); stale.run(); advance(60000);
        check(c.meters==317 && c.clears==0 && s.ac.starts==1 && q.queue.isEmpty());
        input(); write(310); advance(50000);check(s.ac.starts==2);
        advance(10000);check(c.clears==1);
        System.out.println("CP silence: probe, same-distance reply, accepted-only, ownership guards and bounded Binder retry passed");
    }
}
