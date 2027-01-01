// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DAaBridge;

import android.app.Activity;
import android.os.SystemClock;
import android.view.View;
import android.os.SystemProperties;
import com.google.android.projection.protocol.GalReceiver;
import com.google.android.projection.protocol.VendorExtensionBase;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import kr.danpung.dnative.AaClimateBridgeFixture;

/** Drive the production channel worker synchronously with the host monotonic clock. */
public final class AaListenRefreshTest {
    private static final String SPEC = "v2:compact:HEAT_DRV,HEAT_PASS,STEER_HEAT,HEAT_RL,HEAT_RR:FAN_DIR,AC,DUAL";
    private static final int[] CONTROLS = {10, 11, 17, 12, 13, 3, 4, 7};
    private static final int[] ORDER = {4, 7, 17, 12, 13, 3, 10, 11};
    private static final long HOUR = 3600000L;
    private static final long[] BURST = {0, 1183, 2116, 4731, 6064};
    private static final Class<DanpungCarControl> CC = DanpungCarControl.class;
    private static final class Car implements AaClimateBridgeFixture.Daemon {
        final int[] state = {0,45,3,1,0,0,0,1,47,0,0,0,0,1,1,0,0,0xfe000,0,-1,-1,0,12,0x3f19,0,1};
        boolean down, smart;
        int reads, writes;
        public int[] reply(int op, int expected) {
            if (op != 0) {
                writes++;
                if (down) return null;
                if (op == 27 && (expected >>> 8) == state[13]) state[13] = expected & 255;
                else if (smart && op == 11 && expected == state[9]) state[9] ^= 1;
                else if (smart && op == 14 && expected == state[12]) state[12] ^= 1;
                else if (smart && op == 22 && (expected >>> 8) == state[2]) state[2] = expected & 255;
                else return null;
                int[] reply = state.clone();
                reply[0] = 1;
                return reply;
            }
            reads++;
            return down ? null : state.clone();
        }
    }

    private static void check(boolean yes, String reason) {
        if (!yes) throw new AssertionError(reason);
    }

    static Field field(String name) throws Exception {
        Field f = CC.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static long deadline(int[] row,int i) {
        return (row[i]&0xffffffffL)|((long)row[i+1]<<32);
    }

    static void invoke(DanpungCarControl c, String name, byte[] packet) throws Exception {
        Method m = packet == null ? CC.getDeclaredMethod(name) : CC.getDeclaredMethod(name, byte[].class);
        m.setAccessible(true);
        if (packet == null) m.invoke(c);
        else m.invoke(c, packet);
    }

    private static DanpungCarControl session(Car car, Activity activity) throws Exception {
        int[] seed = car.state.clone();
        if (car.smart) seed[17] |= (1 << 25) | (1 << 26);
        return session(seed, car.smart ? SPEC.replace("STEER_HEAT", "SMART_WHEEL") : SPEC, activity);
    }

    static DanpungCarControl session(int[] seed, String layout, Activity activity) throws Exception {
        int[] spec = AaCodecProbe.parseLayout(layout);
        int[] session = AaCodecProbe.session(spec, seed, 18);
        check(((spec[DanpungCcProto.SPEC_FLAGS] & DanpungCcProto.FLAG_USE_MAX_AC) != 0)
                == layout.contains("SMART_WHEEL"), "initial preference");
        check(session != null && session.length == 17, "discovery session");
        String name = AaCodecProbe.name(spec, session[DanpungCarControl.SESSION_VENT],
                session[DanpungCarControl.SESSION_STEPS], session[DanpungCarControl.SESSION_ENABLED]);
        Constructor<?> make = CC.getDeclaredConstructors()[0];
        make.setAccessible(true);
        Constructor<GalReceiver> owner = GalReceiver.class.getDeclaredConstructor();
        owner.setAccessible(true);
        DanpungCarControl c = (DanpungCarControl) make.newInstance(owner.newInstance(),
                name.getBytes(java.nio.charset.StandardCharsets.US_ASCII), spec, session, seed, DanpungCcGuard.open(activity.getFilesDir()), activity);
        field("current").set(null, c);
        c.onChannelOpened();
        invoke(c, "car", null);
        c.sent.clear();
        return c;
    }

    static byte[] request(int... pairs) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(128);
        b.write(3);
        for (int pair : pairs) {
            byte[] property = DanpungCcProto.property(pair, 0);
            b.write(10);
            b.write(property.length);
            b.write(property, 0, property.length);
        }
        return b.toByteArray();
    }

    private static void listen(DanpungCarControl c, int... pairs) throws Exception {
        int before = c.sent.size();
        byte[] message = request(pairs);
        invoke(c, "message", message);
        int[] offsets = new int[pairs.length * 2];
        check(AaCodecProbe.listeners(message, offsets, pairs.length) == pairs.length, "valid subscription");
        byte[] expected = AaCodecProbe.listenersResponse(message, offsets, pairs.length, new int[pairs.length]);
        check(c.sent.size() > before && Arrays.equals(c.sent.get(before), expected), "one immediate ACK in request order");
    }

    private static int count(DanpungCarControl c, int id) {
        int n = 0;
        for (byte[] msg : c.sent) if ((msg[0] & 255) == 128 && (msg[1] & 255) == id) n++;
        return n;
    }

    private static void tick(DanpungCarControl c, long elapsed) throws Exception {
        SystemClock.testElapsed = HOUR + elapsed;
        if (deadline((int[])field("timing").get(c),0) <= SystemClock.testElapsed) invoke(c, "car", null);
    }

    private static void replay(Car car, Activity activity) throws Exception {
        SystemClock.testElapsed = 100L;
        DanpungCarControl c = session(car, activity);
        listen(c, CONTROLS);
        check(count(c, 5) == 8 && car.reads > 0, "first batch with live hardware");
        tick(c, -200);
        c.sent.clear();
        car.reads = 0;
        for (int i = 0; i < BURST.length; i++) {
            SystemClock.testElapsed = HOUR + BURST[i];
            listen(c, i % 2 == 0 ? CONTROLS : ORDER);
            tick(c, BURST[i]);
            check(!SystemProperties.get(DanpungAaSide.PROP_PAUSE).isEmpty() == (i >= 3), "full request threshold");
        }
        System.out.println("five batches ack=" + count(c, 4) + " data=" + count(c, 5)
                + " groups=" + count(c, 7) + " reads=" + car.reads);
        {
            check(count(c, 4) == 5 && count(c, 5) <= 16 && count(c, 7) == 0, "bounded duplicate snapshots");
            c.sent.clear();
            car.state[DanpungAaClimateClient.AC] = 1;
            tick(c, 7100);
            check(count(c, 5) == 1, "a real change is delivered on the next poll");
            tick(c, 8200);
            tick(c, 9300);
            check(count(c, 5) == 9, "one complete snapshot after quiet");
            tick(c, 10400);
            check(count(c, 5) == 9, "no repeating timer");
        }
        check(DanpungAaSide.takePause(SystemClock.testElapsed), "pause armed once");
        check(!DanpungAaSide.takePause(SystemClock.testElapsed), "no permanent block");
        car.down = false;
        SystemClock.testElapsed = HOUR + 30000;
        listen(c, CONTROLS);
        c.sent.clear();
        car.down = true;
        SystemClock.testElapsed += 10L;
        listen(c, DanpungCcProto.PAIR_UNITS);
        System.out.println("one missed read on incremental listen data=" + count(c, 5));
        check(count(c, 5) == 1, "units reply without withdrawing unrelated live values");
        c.sent.clear();
        tick(c, 32600);
        check(count(c, 5) == 8, "stale deadline withdraws every dynamic item exactly once");
        tick(c, 34000);
        check(count(c, 5) == 8, "no repeated withdrawals");
        car.down = false;
        tick(c, 35500);
        check(count(c, 5) == 16, "availability restored");
        check(car.writes == 0, "LISTEN never actuates the car");
    }

    private static void safety(Car car, Activity activity) throws Exception {
        SystemClock.testElapsed = HOUR + 40000;
        DanpungCarControl c = session(car, activity);
        listen(c, CONTROLS);
        c.sent.clear();
        for (int n = 0; n < 6; n++) {
            SystemClock.testElapsed += 150;
            listen(c, DanpungCcProto.PAIR_UNITS);
            listen(c, 3, 4, 7);
        }
        check(count(c, 4) == 12 && SystemProperties.get(DanpungAaSide.PROP_PAUSE).isEmpty(),
                "no pause from singleton and partial subscriptions");
        SystemClock.testElapsed += 20000;
        for (int i = 0; i < 4; i++) {
            c.sent.clear();
            invoke(c, "closed", null);
            c.onChannelOpened();
            SystemClock.testElapsed += 3500;
            listen(c, CONTROLS);
            check(count(c, 5) == 8, "full refresh after every reopen");
        }
        check(SystemProperties.get(DanpungAaSide.PROP_PAUSE).isEmpty(), "four requests spanning over 10 s");
        SystemClock.testElapsed += 200;
        listen(c, ORDER);
        check(DanpungAaSide.takePause(SystemClock.testElapsed), "rolling 10 s crosses channel reopen");
        check(!DanpungAaSide.takePause(SystemClock.testElapsed), "already consumed");
        car.state[DanpungAaClimateClient.CAN_WRITE] = 0;
        c.sent.clear();
        listen(c, 7);
        listen(c, 4);
        check(count(c, 7) == 0, "two requests do not prove two independent disabled samples");
        SystemClock.testElapsed += 1000;
        invoke(c, "car", null);
        check(count(c, 7) == 1, "confirmed disabled group");
        car.state[DanpungAaClimateClient.CAN_WRITE] = 1;
        car.down = true;
        listen(c, 4);
        int reads = car.reads;
        invoke(c, "message", SmartSeatSessionTest.hex("80010a0c08858a80a90112041202010412021800"));
        invoke(c, "car", null);
        check(car.reads > reads && count(c, 2) == 1 && car.writes == 0, "failed read cannot authorize a SET");
        car.down = false;
        field("current").set(null, null);
    }

    private static void directions(Car car, Activity activity) throws Exception {
        SystemClock.testElapsed += 20000;
        car.state[10] = 1;
        car.state[13] = 3;
        car.state[17] = 1 << 27;
        DanpungCarControl c = session(car, activity);
        String live = "0a0c08818a80aa01120412020104";
        String choices = "0a0c08918a84aa01120412020104";
        String array = "120732050a030102031801";
        car.down = true;
        invoke(c, "message", SmartSeatSessionTest.hex("8003" + choices));
        check(c.sent.size() == 2 && Arrays.equals(c.sent.get(0), SmartSeatSessionTest.hex("80040a10" + choices + "1000"))
                && Arrays.equals(c.sent.get(1), SmartSeatSessionTest.hex("8005" + choices + array)),
                "read-only available directions 1/2/3 are returned as a nested int32 array even during a missed read");
        c.sent.clear();
        byte[] writeList = SmartSeatSessionTest.hex("8001" + choices + "12020801");
        int[] parsed = new int[DanpungCcProto.S_WORDS];
        invoke(c, "message", writeList);
        check(car.writes == 0 && count(c, 2) == 1 && AaCodecProbe.setRequest(writeList, parsed)
                && Arrays.equals(c.sent.get(0), DanpungCcProto.setResponse(writeList, parsed, -26)),
                "cannot write to the direction list");
        c.sent.clear();
        car.down = false;
        listen(c, 3);
        check(count(c, 5) == 1 && Arrays.equals(c.sent.get(1), SmartSeatSessionTest.hex("8005" + live + "120208021801")),
                "AUTO with physical floor mode, initial state");
        c.sent.clear();
        for (int mode : new int[]{1, 2, 3, 4, 10, 0, 3}) {
            car.state[13] = mode;
            SystemClock.testElapsed += 1100;
            invoke(c, "car", null);
            int aa = mode == 1 ? 1 : mode == 2 ? 3 : mode == 3 ? 2 : mode == 4 ? 6 : 4;
            String event = mode == 0 ? "1802" : "1202080" + aa + "1801";
            check(count(c, 5) == 1 && Arrays.equals(c.sent.get(0), SmartSeatSessionTest.hex("8005" + live + event))
                    && car.writes == 0, "panel mode " + mode + " reports its own value, no echo write");
            c.sent.clear();
        }
        invoke(c, "message", SmartSeatSessionTest.hex("80030a0608918a84aa01"));
        check(count(c, 5) == 1 && Arrays.equals(c.sent.get(1), SmartSeatSessionTest.hex("8005" + choices + array)),
                "property-wide subscription sends the same seat-scoped list");
        c.sent.clear();
        invoke(c, "message", SmartSeatSessionTest.hex("8001" + live + "12020803"));
        invoke(c, "car", null);
        SystemClock.testElapsed += 100;
        invoke(c, "car", null);
        check(car.writes == 1 && car.state[13] == 2 && count(c, 5) == 1 && count(c, 2) == 1
                && Arrays.equals(c.sent.get(0), SmartSeatSessionTest.hex("8005" + live + "120208031801"))
                && Arrays.equals(c.sent.get(1), SmartSeatSessionTest.hex("8002" + live + "1000")),
                "AA face+floor SET uses a single direct operation under AUTO and confirms the new state");
        field("current").set(null, null);
    }

    /** Reopen the same receiver while the real worker is inside a DCore call.
     * A corrected status-2 comparison must not authorize a retry on the next channel. */
    private static void reopen(Activity activity, int target, boolean inWrite) throws Exception {
        SystemClock.testElapsed = HOUR + 200000L;
        Car car = new Car();
        car.state[10] = 1;
        car.state[13] = 3;
        car.state[17] = 1 << 27;
        AaClimateBridgeFixture.daemon = car;
        DanpungCarControl phone = session(car.state.clone(), "v2:compact:FAN_DIR:AC", activity);
        listen(phone, 4);
        phone.sent.clear();
        car.state[9] = 1; // A/C changed after the old subscription.
        if (!inWrite) SystemClock.testElapsed += 1200;
        CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
        AaClimateBridgeFixture.daemon = (op, expected) -> {
            if (entered.getCount() != 0 && (op != 0) == inWrite) {
                entered.countDown();
                if (!resume.await(5, TimeUnit.SECONDS)) return null;
                if (inWrite) {
                    car.state[13] = 1;
                    int[] newer = car.state.clone();
                    newer[0] = 2;
                    return newer;
                }
            }
            return car.reply(op, expected);
        };
        String direction = "0a0c08818a80aa01120412020104";
        String set = "8001" + direction + "1202080";
        phone.onMessage(SmartSeatSessionTest.hex(set + target));
        Thread worker = new Thread(phone, "test-channel-reopen");
        worker.start();
        try {
            check(entered.await(5, TimeUnit.SECONDS), "old SET reached DCore");
            if (inWrite) for (int i = 0; i < 8; i++) phone.onChannelOpened(); // saturate diagnostic events
            phone.onChannelClosed();
            phone.onMessage(SmartSeatSessionTest.hex(set + 3)); // packet in the closed interval
            phone.onChannelOpened();
            phone.onMessage(request(3));
            resume.countDown();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (phone.sent.size() < 2 && System.nanoTime() < until) Thread.sleep(2);
            String live = "8005" + direction + "1202080" + (inWrite ? 1 : 2) + "1801";
            check(car.writes == 0 && phone.sent.size() == 2 && phone.sent.get(0)[1] == 4
                    && Arrays.equals(phone.sent.get(1), SmartSeatSessionTest.hex(live)),
                    "no old write, retry, ACK or A/C update after reopen " + target + "/" + inWrite);

            phone.onMessage(SmartSeatSessionTest.hex(set + 3));
            until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (count(phone, 2) == 0 && System.nanoTime() < until) {
                SystemClock.testElapsed += 25;
                Thread.sleep(10);
            }
            check(car.writes == 1 && car.state[13] == 2 && phone.sent.size() == 4
                    && Arrays.equals(phone.sent.get(2), SmartSeatSessionTest.hex("8005" + direction + "120208031801"))
                    && Arrays.equals(phone.sent.get(3), SmartSeatSessionTest.hex("8002" + direction + "1000")),
                    "new channel writes once and confirms value before ACK");
        } finally {
            resume.countDown();
            phone.destroy();
            worker.join(3000);
            check(!worker.isAlive(), "old worker exited");
        }
    }

    private static byte[] maxAc(int value) {
        byte[] data = request(DanpungCcProto.PAIR_MAX_AC);
        byte[] message = Arrays.copyOf(data,data.length + 4);
        message[1] = 1;
        message[data.length] = 18;
        message[data.length + 1] = 2;
        message[data.length + 2] = 24;
        message[data.length + 3] = (byte)value;
        return message;
    }

    private static void pump(DanpungCarControl c,int n) throws Exception {
        for (int i=0;i<n;i++) {
            SystemClock.testElapsed += 150;
            invoke(c,"car",null);
        }
    }

    public static final class RetryGuard extends SmartSeatSessionTest.Focus {
        boolean camera, call;
        @Override public boolean cy() { return camera; }
        @Override public boolean isCalling() { return call; }
    }

    /** Simulate a pause delivered while GPM is answering the last camera query. */
    public static final class PausingFocus extends SmartSeatSessionTest.Focus {
        final Activity activity;
        boolean transitioned;
        PausingFocus(Activity activity) { this.activity = activity; }
        @Override public boolean cy() {
            transitioned = true;
            DanpungCarControl.paused(activity);
            return false;
        }
    }

    private static void lostForeground(Activity activity) throws Exception {
        PausingFocus focus = new PausingFocus(activity);
        DanpungCarControl.resumed(activity, focus, new View());
        boolean allowed = DanpungCarControl.labForeground();
        check(focus.transitioned && !allowed, "pause during OEM getter must veto this dispatch");
        DanpungCarControl.resumed(activity, new SmartSeatSessionTest.Focus(), new View());
        check(DanpungCarControl.labForeground(), "active foreground can be acquired again");

        Car car = new Car();
        car.smart = true;
        car.state[17] |= 1 << 14;
        AaClimateBridgeFixture.daemon = car;
        DanpungCarControl channel = session(car.state.clone(), "v2:compact:FAN_SPEED:AC", activity);
        listen(channel, DanpungCcProto.PAIR_FAN);
        invoke(channel, "message", fan(4));
        PausingFocus last = new PausingFocus(activity);
        DanpungCarControl.resumed(activity, last, new View());
        invoke(channel, "car", null);
        check(last.transitioned && car.writes == 0 && count(channel, 2) == 1,
                "stale foreground cannot issue even the first DCore write");
        field("current").set(null, null);
        DanpungCarControl.resumed(activity, new SmartSeatSessionTest.Focus(), new View());
    }

    // The same Activity and VideoView can lose eligibility without an onPause.
    public static final class SwitchingFocus extends SmartSeatSessionTest.Focus {
        final int mode;
        boolean changed;
        SwitchingFocus(int mode) {this.mode=mode;}
        @Override public boolean cy() {
            changed=true;
            if (mode==6) SystemProperties.set("sys.danpung.aaev","0");
            if (mode==7) SystemProperties.set("sys.danpung.diag","0");
            if (mode==8) SystemProperties.set("sys.danpung.dest","");
            if (mode==9) SystemClock.testElapsed+=1201;
            return false;
        }
        @Override public boolean isCalling() { return changed && mode==1; }
    }
    private static void destinationGate(Activity activity) throws Exception {
        java.util.Map<String,String> restore=new java.util.HashMap<String,String>(SystemProperties.VALUES);
        StringBuilder bad=new StringBuilder();
        final String id="aa.0123456789abcdef";
        Constructor<GalReceiver> make=GalReceiver.class.getDeclaredConstructor();
        make.setAccessible(true);
        GalReceiver receiver=make.newInstance();
        try{
            SystemProperties.set(DanpungCarControl.KEY,"0");
            SystemProperties.set("sys.danpung.evm","1");
            SystemProperties.set("sys.danpung.aaev","0");
            SystemProperties.set("persist.danpung.aa.version","6.1");
            for(int bits=0;bits<7;bits++){
                SystemProperties.set("sys.danpung.evm",(bits&1)!=0?"1":"0");
                SystemProperties.set("sys.danpung.diag",(bits&2)!=0?"1":"0");
                SystemProperties.set("persist.danpung.aa.version",(bits&4)!=0?"6.1":"1.6");
                VendorExtensionBase.registered=null;
                DanpungCarControl.start(receiver,1L,activity);
                check(VendorExtensionBase.registered==null,"no CarIntent on classic, non-EV or retail "+bits);
                DanpungCarControl.stop(receiver);
            }
            SystemProperties.set("sys.danpung.evm","1");
            SystemProperties.set("sys.danpung.diag","1");
            VendorExtensionBase.registered=null;
            DanpungCarControl.start(receiver,1L,activity);
            VendorExtensionBase ext=VendorExtensionBase.registered;
            check(ext!=null && ext.getClass().getSimpleName().equals("CarIntent"),"missing EV developer capability before enable");
            check(ext.serviceId == 22, "CarIntent collided with AAC guidance: " + ext.serviceId);
            check(DanpungCarControl.labDestination(receiver,0,null,null)==-3,"send is off by default");
            SystemProperties.set("sys.danpung.aaev","1");
            check(DanpungCarControl.labDestination(receiver,0,null,null)==0,"late enable needs no version renegotiation");
            check(DanpungCarControl.labDestination(make.newInstance(),0,null,null)==-6,"different receiver");
            SystemProperties.set("sys.danpung.aaev","0");
            check(DanpungCarControl.labDestination(receiver,0,null,null)<0,"withdrawn service");
            SystemProperties.set("sys.danpung.aaev","1");
            Method opened=ext.getClass().getDeclaredMethod("onChannelOpened");
            opened.setAccessible(true);
            opened.invoke(ext);
            for(int mode : new int[]{0,1,6,7,8,9}) {
                SystemProperties.set("sys.danpung.aaev","1");
                SystemProperties.set("sys.danpung.diag","1");
                SystemProperties.set("sys.danpung.dest",id);
                SwitchingFocus stock=new SwitchingFocus(mode);
                DanpungCarControl.resumed(activity,stock,new View());
                int token=DanpungCarControl.labDestination(receiver,0,null,null);
                check(token>0,"open CarIntent");
                int before=ext.sent.size();
                final long queued=SystemClock.elapsedRealtime();
                int status=DanpungCarControl.labDestination(receiver,token,new byte[]{(byte)128,1,8,1},()->{
                    int flags=kr.danpung.usbexisting.WirelessPolicy.bits(true,"1".equals(SystemProperties.get("sys.danpung.diag")),
                            id.equals(SystemProperties.get("sys.danpung.dest")),true);
                    return kr.danpung.usbexisting.WirelessPolicy.decide(305,1,flags,0,0,SystemClock.elapsedRealtime(),queued)==1;
                });
                if(!stock.changed || (status==1)!=(mode==0)||ext.sent.size()!=before+(mode==0?1:0))
                    bad.append(" EV").append(mode).append('=').append(status);
            }
        }finally{
            DanpungCarControl.stop(receiver);
            VendorExtensionBase.registered=null;
            SystemProperties.VALUES.clear();
            SystemProperties.VALUES.putAll(restore);
            DanpungCarControl.resumed(activity,new SmartSeatSessionTest.Focus(),new View());
        }
        check(bad.length()==0,"invalidated destination leaked:"+bad);
    }

    private static void radioGate(Activity activity) throws Exception {
        java.util.Map<String,String> restore=new java.util.HashMap<String,String>(SystemProperties.VALUES);
        Constructor<GalReceiver> make=GalReceiver.class.getDeclaredConstructor();
        make.setAccessible(true);
        GalReceiver receiver=make.newInstance();
        try {
            SystemProperties.set(DanpungCarControl.KEY,"0");
            SystemProperties.set("sys.danpung.evm","0");
            for (int bits=0;bits<16;bits++) {
                activity.radioPermission=(bits&1)!=0;
                SystemProperties.set("sys.danpung.diag",(bits&2)!=0?"1":"0");
                SystemProperties.set("sys.danpung.aaradio",(bits&4)!=0?"1":"0");
                SystemProperties.set("persist.danpung.aa.version",(bits&8)!=0?"6.1":"1.6");
                VendorExtensionBase.registered=null;
                DanpungCarControl.start(receiver,1L,activity);
                VendorExtensionBase endpoint=VendorExtensionBase.registered;
                if (bits!=15) check(endpoint==null,"unqualified radio "+bits);
                else {
                    check(endpoint!=null && endpoint.serviceId==23, "radio 23, separate from 13, 20, 21 and 22");
                    Method name=endpoint.getClass().getDeclaredMethod("getServiceName");
                    Method open=endpoint.getClass().getDeclaredMethod("onChannelOpened");
                    Method receive=endpoint.getClass().getDeclaredMethod("onMessage",byte[].class);
                    Method close=endpoint.getClass().getDeclaredMethod("onChannelClosed");
                    for (Method m : new Method[]{name,open,receive,close}) m.setAccessible(true);
                    check("dpradio:".equals(name.invoke(endpoint)), "matching endpoint carrier");
                    open.invoke(endpoint);
                    receive.invoke(endpoint,(Object)new byte[]{(byte)128,34,8,1});
                    close.invoke(endpoint);
                    int count=endpoint.sent.size();
                    receive.invoke(endpoint,(Object)new byte[]{(byte)128,34,8,1});
                    check(count==endpoint.sent.size(), "a closed channel sends nothing");
                }
                DanpungCarControl.stop(receiver);
            }
        } finally {
            DanpungCarControl.stop(receiver);
            activity.radioPermission=false;
            VendorExtensionBase.registered=null;
            SystemProperties.VALUES.clear();
            SystemProperties.VALUES.putAll(restore);
        }
    }

    private static void lateGate(Activity main) throws Exception {
        StringBuilder bad=new StringBuilder();
        for (int mode=0;mode<=5;mode++) {
            final SwitchingFocus focus=new SwitchingFocus(mode);
            Activity screen=new Activity(){
                @Override public boolean hasWindowFocus(){return !(focus.changed&&focus.mode==2);}
                @Override public boolean isFinishing(){return focus.changed&&focus.mode==3;}
            };
            View view=new View(){
                @Override public boolean isShown(){return !(focus.changed&&focus.mode==4);}
                @Override public int getWindowVisibility(){return focus.changed&&focus.mode==5?8:VISIBLE;}
            };
            DanpungCarControl.resumed(main,new SmartSeatSessionTest.Focus(),new View());
            Car car=new Car();
            car.smart=true;
            car.state[17]|=1<<14;
            AaClimateBridgeFixture.daemon=car;
            DanpungCarControl channel=session(car.state.clone(),"v2:compact:FAN_SPEED:AC",main);
            listen(channel,DanpungCcProto.PAIR_FAN);
            invoke(channel,"message",fan(4));
            DanpungCarControl.resumed(screen,focus,view);
            invoke(channel,"car",null);
            pump(channel,4);
            if (!focus.changed || car.writes!=(mode==0?1:0) || count(channel,2)!=1)
                bad.append(" set").append(mode).append('=').append(car.writes);
            focus.changed=false;
            if (DanpungCarControl.labForeground()!=(mode==0))bad.append(" lab").append(mode);
            focus.changed=false;
            int[] scratch=new int[32];
            java.util.Arrays.fill(scratch,95);
            Method collect=CC.getDeclaredMethod("sampleWindow",int[].class,int.class);
            collect.setAccessible(true);
            collect.invoke(null,scratch,20);
            check(scratch[19]==95 && scratch[20]==1 && focus.changed, "media sample offsets");
            int result=kr.danpung.dnative.DAaBridge.projection(168,
                    java.util.Arrays.copyOfRange(scratch,20,32),null,0,0);
            if ((result==0)!=(mode==0))bad.append(" media").append(mode);
            field("current").set(null,null);
            DanpungCarControl.paused(screen);
        }
        DanpungCarControl.resumed(main,new SmartSeatSessionTest.Focus(),new View());
        check(bad.length()==0,"state changed while querying camera:"+bad);
    }

    /** A valid foreground answer can still arrive too late for the requested write. */
    public static final class SlowFocus extends SmartSeatSessionTest.Focus {
        int delay;
        @Override public boolean cy() {
            SystemClock.testElapsed+=delay;
            return false;
        }
    }

    private static void slowCamera(Activity activity) throws Exception {
        for (int delay:new int[]{1000,1001,2500,2501}) {
            Car car=new Car();
            car.smart=true;
            car.state[17]|=1<<14;
            AaClimateBridgeFixture.daemon=car;
            DanpungCarControl channel=session(car.state.clone(),"v2:compact:FAN_SPEED:AC",activity);
            listen(channel,DanpungCcProto.PAIR_FAN);
            invoke(channel,"message",fan(4));
            SlowFocus focus=new SlowFocus();
            focus.delay=delay;
            DanpungCarControl.resumed(activity,focus,new View());
            invoke(channel,"car",null);
            check(car.writes==(delay==1000?1:0) && car.state[2]==(delay==1000?4:3),
                    "camera query "+delay+"ms, observed writes="+car.writes);
            check((field("values").get(channel)!=null)==(delay<=2500),"display evidence after "+delay+"ms");
            field("current").set(null,null);
            DanpungCarControl.resumed(activity,new SmartSeatSessionTest.Focus(),new View());
        }
    }

    private static byte[] fan(int level) {
        byte[] m = maxAc(level), id = request(DanpungCcProto.PAIR_FAN);
        byte[] result = Arrays.copyOf(id, id.length + 4);
        result[1] = 1;
        System.arraycopy(m, m.length - 4, result, id.length, 4);
        result[result.length - 2] = 8;
        return result;
    }

    private static void retryGate(Activity activity, boolean camera) throws Exception {
        RetryGuard focus = new RetryGuard();
        DanpungCarControl.resumed(activity, focus, new View());
        Car car = new Car();
        car.smart = true;
        car.state[17] |= 1 << 14;
        AaClimateBridgeFixture.daemon = (op, expected) -> {
            if (op == 0 || car.writes != 0) return car.reply(op, expected);
            car.writes++;
            focus.camera = camera;
            focus.call = !camera;
            car.state[2] = 5;
            int[] correction = car.state.clone();
            correction[0] = 2;
            return correction;
        };
        int[] seed = car.state.clone();
        seed[17] |= (1 << 25) | (1 << 26);
        DanpungCarControl c = session(seed, "v2:compact:SMART_WHEEL,FAN_SPEED:AC,RECIRC", activity);
        listen(c, DanpungCcProto.PAIR_FAN);
        invoke(c, "message", fan(4));
        invoke(c, "car", null);
        check(car.writes == 1 && count(c, 2) == 1 && car.state[2] == 5,
                "a new camera or call blocks a corrected retry");
        field("current").set(null, null);
        DanpungCarControl.resumed(activity, new SmartSeatSessionTest.Focus(), new View());
    }

    private static void interruptMax(Activity activity, int mode) throws Exception {
        SystemClock.testElapsed += 20000;
        Car car = new Car();
        car.smart = true;
        car.state[17] |= 1 << 14;
        AaClimateBridgeFixture.daemon = car;
        int[] seed = car.state.clone();
        seed[17] |= (1 << 25) | (1 << 26);
        DanpungCarControl c = session(seed, "v2:compact:SMART_WHEEL,FAN_SPEED:AC,RECIRC", activity);
        int max = DanpungCcProto.PAIR_MAX_AC;
        listen(c, max, DanpungCcProto.PAIR_FAN);
        invoke(c, "message", fan(4));
        invoke(c, "car", null);
        check(car.state[2] == 4 && car.writes == 1, "first write");
        // The next channel still owes the 100 ms physical write gap.
        SystemClock.testElapsed += 20;
        invoke(c, "closed", null);
        c.onChannelOpened();
        listen(c, max);
        invoke(c, "message", maxAc(1));
        invoke(c, "car", null);
        check(car.writes == 1, "rate limit survives close");
        car.state[2] = 8;
        car.state[9] = car.state[12] = 1;
        pump(c, 2);
        check(car.writes == 1, "physical MAX reached during the wait");
        if (mode == 4) {
            car.state[11] = 1;
            pump(c, 10);
            car.state[11] = 0;
            invoke(c, "message", maxAc(0));
            pump(c, 5);
            check(car.writes == 1, "defrost withdraws saved values");
        } else {
            invoke(c, "message", maxAc(0));
            invoke(c, "car", null);
            check(car.writes == 2 && car.state[9] == 0, "saved MAX settings were available");
            invoke(c, "closed", null);
            c.onChannelOpened();
            if (mode == 1) car.state[2] = 6;
            if (mode == 2) SystemClock.testElapsed += 3001;
            if (mode == 3) car.state[11] = 1;
            listen(c, max);
            pump(c, 2);
            check(car.writes == 2, "reopening cannot replay an old SET");
            invoke(c, "message", maxAc(0));
            pump(c, 6);
            if (mode == 0) {
                check(car.writes == 4 && car.state[9] == 0 && car.state[12] == 0 && car.state[2] == 4,
                        "a new OFF with exact readback restores the original settings");
                car.state[9] = car.state[12] = 1;
                car.state[2] = 8;
                invoke(c, "message", maxAc(0));
                pump(c, 5);
                check(car.writes == 4, "completed OFF consumed the saved values");
            } else check(car.writes == 2, "panel change, timeout or defrost vetoes restore " + mode);
        }
        field("current").set(null, null);
    }

    private static void smart(Car car, Activity activity) throws Exception {
        car.smart = true;
        car.state[2] = 3;
        car.state[9] = car.state[12] = 0;
        car.state[17] |= 1 << 14;
        int start = car.writes;
        DanpungCarControl c = session(car,activity);
        listen(c,DanpungCcProto.PAIR_MAX_AC);
        c.sent.clear();
        invoke(c,"message",maxAc(1));
        pump(c,5);
        check(car.writes==start+3 && DanpungCcProto.usable(car.state) && car.state[11]==0
                        && car.state[9]==1 && car.state[12]==1 && car.state[2]==8 && count(c,2)==1,
                "smart MAX A/C on confirms each of three writes");
        invoke(c,"message",maxAc(0));
        pump(c,5);
        check(car.writes==start+6 && DanpungCcProto.usable(car.state) && car.state[11]==0
                        && car.state[9]==0 && car.state[12]==0 && car.state[2]==3 && count(c,2)==2,
                "smart MAX A/C off restores prior values");
        invoke(c,"message",maxAc(1));
        pump(c,1);
        car.state[2]=4;
        pump(c,5);
        check(car.writes==start+7 && car.state[2]==4 && car.state[12]==0,
                "a physical fan operation stops the remaining steps");
        car.state[DanpungAaClimateClient.FRONT_DEFROST]=1;
        invoke(c,"message",maxAc(1));
        pump(c,5);
        check(car.writes==start+7,"no smart operations while front defrost active");
        field("current").set(null,null);
    }

    private static void negotiation(Car car, Activity activity) throws Exception {
        SystemClock.testElapsed += 1000;
        SmartSeatSessionTest.installWindowsRename();
        String dpi = "persist.danpung.aa.dpi";
        SystemProperties.set(dpi, "180");
        Constructor<GalReceiver> make = GalReceiver.class.getDeclaredConstructor();
        make.setAccessible(true);
        GalReceiver a = make.newInstance(), b = make.newInstance();
        check(DanpungAaSide.requestPause(SystemClock.testElapsed), "queue pause");
        int reads = car.reads;
        VendorExtensionBase.registered = null;
        DanpungAaSide.begin();
        DanpungCarControl.start(a, 1L, activity);
        check(DanpungAaSide.height(1920, 720, 240, 167, 60, 3) == 720
                && DanpungAaSide.density(1920, 720, 240, 167, 60, 3) == 180, "skip only Hero");
        check(VendorExtensionBase.registered == null && car.reads == reads
                && "paused".equals(SystemProperties.get(DanpungCarControl.PROP_DIAG)), "no stale service or DCL read");
        DanpungCarControl.stop(b);
        check("paused".equals(SystemProperties.get(DanpungCarControl.PROP_DIAG)), "unrelated stop");
        DanpungCarControl.stop(a);
        check(SystemProperties.get(DanpungCarControl.PROP_DIAG).isEmpty(), "end of paused connection");
        DanpungAaSide.begin();
        DanpungCarControl.start(b, 2L, activity);
        try {
            check(VendorExtensionBase.registered != null && DanpungAaSide.height(1920, 720, 240, 167, 60, 3) == 722,
                    "restore service and Hero on following connection");
            check("1".equals(SystemProperties.get(DanpungCarControl.KEY)) && "180".equals(SystemProperties.get(dpi)),
                    "saved settings unchanged");
        } finally {
            DanpungCarControl.stop(b);
            SystemProperties.set(dpi, "");
            VendorExtensionBase.registered = null;
        }
    }

    private static void panel(int[] sample, int profile, int reason) {
        int[] levels = new int[DanpungCcProto.LISTENER_SLOTS + 5];
        int mode = sample == null ? 0 : sample[DanpungAaClimateClient.CAN_WRITE];
        int mask = DAaBridge.nativeControlSnapshot(mode, sample, 0, 0, -1, levels);
        if (sample == null) check(mask == 0, "no controls authorized without a reading");
        check(mask >= 0 && levels[DanpungCcProto.LISTENER_SLOTS] == profile, "range tag");
        check(levels[DanpungCcProto.LISTENER_SLOTS + 1] == reason, "vent reason " + reason);
        check(((mask & (1 << DanpungCcProto.PAIR_DIRECTION)) != 0) == (reason == 0), "same enabled mask");
    }

    private static void guardPublication(Activity app) throws Exception {
        String prop=DanpungCcGuard.PROP_GUARD;
        String previous=SystemProperties.get(prop);
        DanpungCcGuard.AtomicReplace move=DanpungCcGuard.hostReplace;
        try {
            DanpungCcGuard.open(app.getFilesDir()).clear();
            SmartSeatSessionTest.installWindowsRename();
            DanpungCcGuard.AtomicReplace ok=DanpungCcGuard.hostReplace;
            SystemProperties.set(prop,"0");
            DanpungCcGuard g=DanpungCcGuard.open(app.getFilesDir());
            DanpungCcGuard.hostReplace=(from,to)->false;
            check(g.begin()==DanpungCcGuard.UNWRITABLE && g.count()==0,"failed first receipt");
            DanpungCcGuard.hostReplace=ok;
            check(g.begin()==DanpungCcGuard.GO && g.error(100,100),"first failure");
            g.release();
            g=DanpungCcGuard.open(app.getFilesDir());
            check(g.count()==1 && g.begin()==DanpungCcGuard.GO,"saved first failure");
            DanpungCcGuard.hostReplace=(from,to)->false;
            check(g.error(101,100) && g.blocked(),"second failure");
            check("1".equals(SystemProperties.get(prop)) && DanpungCcGuard.open(app.getFilesDir()).blocked(),
                    "preserve trip on failed second receipt");
            DanpungCcGuard.hostReplace=ok;
            check(g.clear(),"explicit guard reset");
        } finally {
            DanpungCcGuard.hostReplace=move;
            DanpungCcGuard.open(app.getFilesDir()).clear();
            SystemProperties.set(prop,previous);
        }
    }

    private static void replacedDuringStop(final Activity app)throws Exception {
        Constructor<GalReceiver> make=GalReceiver.class.getDeclaredConstructor();
        make.setAccessible(true);
        StringBuilder bad=new StringBuilder();
        final String active=SystemProperties.get("sys.danpung.evm");
        final String channel=SystemProperties.get("sys.danpung.aaev");
        for (int n=0;n<4;n++) {
            final GalReceiver a=make.newInstance(),b=(n&1)==0?a:make.newInstance();
            final boolean withDestination=n>=2;
            SystemProperties.set("sys.danpung.evm",withDestination?"1":"0");
            SystemProperties.set("sys.danpung.aaev",withDestination?"1":"0");
            DanpungCcGuard.open(app.getFilesDir()).clear();
            SystemClock.testElapsed+=20000;
            DanpungAaSide.begin();
            try {
                DanpungCarControl.start(a,41L,app);
                final Object before=field("current").get(null);
                check(before!=null,"initial receiver "+n);
                VendorExtensionBase.destroying=()->{
                    DanpungAaSide.begin();
                    DanpungCarControl.start(b,42L,app);
                };
                DanpungCarControl.stop(a);
                Object after=field("current").get(null);
                DanpungCcGuard guard=DanpungCcGuard.open(app.getFilesDir());
                String marker=new String(java.nio.file.Files.readAllBytes(
                        new java.io.File(app.getFilesDir(),DanpungCcGuard.FILE).toPath()),"US-ASCII");
                if(VendorExtensionBase.destroying!=null||before==after||after==null
                        ||!DAaBridge.controlsReady(b)||guard.count()!=0||!marker.contains("m=1"))
                    bad.append(" case").append(n).append(" live=").append(after!=null)
                        .append(" bound=").append(DAaBridge.controlsReady(b)).append(" marker=").append(marker.trim());
            }finally{
                VendorExtensionBase.destroying=null;
                DanpungCarControl.stop(a);
                if(a!=b)DanpungCarControl.stop(b);
                SystemProperties.set("sys.danpung.evm",active);
                SystemProperties.set("sys.danpung.aaev",channel);
                VendorExtensionBase.registered=null;
                DanpungCcGuard.open(app.getFilesDir()).clear();
            }
        }
        check(bad.length()==0,"shutdown touched replacement:"+bad);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) System.load(args[0]);
        panel(null, 5, 6); // unanswered temperature range and no vent sample
        int[] probe = new Car().state;
        int bits = DanpungAaClimateClient.OPERABLE;
        for (int tag = 0; tag <= 7; tag++) {
            probe[bits] = tag << 20;
            panel(probe, Math.min(5, tag), 5);
        }
        probe[bits] = 1 << DanpungAaClimateClient.SET_VENT_MODE;
        panel(probe, 0, 0);
        probe[bits] = -1;
        probe[DanpungAaClimateClient.AUTO] = -1;
        panel(probe, 5, 4);
        probe[DanpungAaClimateClient.VENT_MODE] = 10;
        panel(probe, 5, 2);
        probe[DanpungAaClimateClient.VENT_MODE] = -1;
        panel(probe, 5, 3);
        probe[DanpungAaClimateClient.CAN_WRITE] = 0;
        panel(probe, 5, 1);
        Activity activity = new Activity();
        Car car = new Car();
        String active = SystemProperties.get(DanpungCarControl.KEY);
        // The codec is loaded, but there is no bound projection receiver yet.
        // An earlier process-local native load must not activate another session.
        SystemProperties.set(DanpungCarControl.KEY, "1");
        Constructor<GalReceiver> make = GalReceiver.class.getDeclaredConstructor();
        make.setAccessible(true);
        GalReceiver unbound = make.newInstance();
        VendorExtensionBase.registered = null;
        try {
            DanpungCarControl.start(unbound, 1L, activity);
            check(VendorExtensionBase.registered == null && car.reads == 0 && car.writes == 0,
                    "no endpoint on inactive DAA");
        } finally {
            DanpungCarControl.stop(unbound);
        }
        AaClimateBridgeFixture.install(car);
        try {
            SystemProperties.set(DanpungCarControl.KEY, "1");
            DanpungCarControl.resumed(activity, new SmartSeatSessionTest.Focus(), new View());
            guardPublication(activity);
            replacedDuringStop(activity);
            replay(car, activity);
            safety(car, activity);
            negotiation(car, activity);
            directions(car, activity);
            smart(car, activity);
            lostForeground(activity);
            lateGate(activity);
            DanpungAaSide.begin();
            Object a = DanpungCarControl.labWindow();
            DanpungAaSide.onCompactVideoConfig(1920,720,0,0,true);
            Object b = DanpungCarControl.labWindow();
            DanpungAaSide.onCompactVideoConfig(1280,720,0,0,true);
            Object next = DanpungCarControl.labWindow();
            check(a!=null && b!=null && next!=null && b!=next && next==DanpungCarControl.labWindow(),
                    "viewport invalidates the old gesture precisely once");
            destinationGate(activity);
            radioGate(activity);
            slowCamera(activity);
            retryGate(activity, true);
            retryGate(activity, false);
            for (int mode = 0; mode <= 4; mode++) interruptMax(activity, mode);
            reopen(activity, 3, false);
            reopen(activity, 2, false);
            reopen(activity, 3, true);
            AaClimateResponseTest.run(activity);
            System.out.println("AA refresh, bounded retries, read failure, one-connection pause and directions passed");
        } finally {
            SystemProperties.set(DanpungCarControl.KEY, active);
            SystemClock.testElapsed = -1L;
            DanpungCarControl.paused(activity);
            AaClimateBridgeFixture.uninstall();
        }
    }
}
