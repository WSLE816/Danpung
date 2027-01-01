// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.SystemProperties;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Real DWireless, real MapActions, synthetic framework and receivers only. */
public final class MapActionsTest {
    // The host runs both protocols. Tests of restored DEX files exercise
    // one app at a time without loading the other app's implementation.
    private static boolean gpm, dipo;
    static final String MODE = "sys.danpung.lab", DEST = "sys.danpung.dest", KEY = "sys.danpung.key";
    static final int[] STOCK = {88,87,84,91,65538,126,127,65537,65540};
    static volatile boolean active = true;
    static volatile Object owner;
    static volatile byte[] frame;
    static volatile String url;
    static volatile int channel = 7;
    static volatile long session = 1;
    static boolean attached, replaceDuringEnd;
    public static boolean labAttached(Object endpoint) {
        if (replaceDuringEnd) MapActions.attachCarPlayInput(endpoint, MapActionsTest.class, new Handler());
        return attached && endpoint == owner;
    }
    public static long knobGeneration() { return session; }
    public static long labSession(Object endpoint) { return owner == endpoint ? session : 0; }
    static int click, turn, zoomSteps;
    public static int labZoom(Object cp, int step) {
        check(zoomSteps < 3 && cp == owner && active);
        check(step == (zoomSteps == 1 ? -1 : 1));
        return ++zoomSteps == 3 ? 2 : 1;
    }
    static String reports = "";

    public boolean isAvOff() { return false; }
    public boolean isGSATerminated() { return true; }
    private boolean loseScreen;
    private volatile int slow, swapWindow;
    public boolean isCurrentGpmMode(boolean audio) {
        if (loseScreen) active=false;
        android.os.SystemClock.T+=slow;
        if(swapWindow!=0)viewport=new Object();
        return audio;
    }
    public static boolean labForeground() { return active; }
    public static boolean labForeground(Object service, Object endpoint) { return active && endpoint == owner; }
    public static int labDestination(Object receiver,int token,byte[] data,java.util.concurrent.Callable<Boolean> valid) throws Exception {
        if (receiver != owner || !active && data != null) return -1;
        if (data == null) return channel;
        if (token != channel || !valid.call()) return -1;
        frame = data;
        return 1;
    }
    private long mNativeInputSource = 1;
    private boolean replaceAtDown, rotateDuringClick, changeCpSession;
    private void replaceInput(boolean cp) {
        if (rotateDuringClick) {
            rotateDuringClick = false;
            press(this,224);
        }
        if (!replaceAtDown) return;
        replaceAtDown = false;
        MapActions.stop(this);
        if (cp) MapActions.attachCarPlayInput(this, MapActionsTest.class, new Handler());
        else MapActions.registerGpmInput(this,this,MapActionsTest.class,STOCK);
        set(KEY, "new-owner");
    }
    private int firstStatus, releaseStatus, downs, ups;
    static Object viewport = new Object();
    public static Object labWindow() { return viewport; }
    private int nativeSendRelativeEvent(long time, int key, int value) {
        check(key == 65536 && time == android.os.SystemClock.elapsedRealtimeNanos());
        if (firstStatus == 0) turn += value;
        return firstStatus;
    }
    private int nativeSendKeyEvent(long time, int key, boolean down, int meta) {
        check(meta == 0 && time == android.os.SystemClock.elapsedRealtimeNanos());
        if (!down) { ups++; return releaseStatus; }
        downs++;
        replaceInput(false);
        if (firstStatus == 0) click = key;
        return firstStatus;
    }
    private int TccCarPlayNativeMethod_OnKnob(boolean down, boolean home, boolean back, int x, int y, int amount) {
        int used=(down?1:0)+(home?1:0)+(back?1:0)+(x==0?0:1)+(y==0?0:1)+(amount==0?0:1);
        check(used<=1 && (x==0 || Math.abs(x)==127) && (y==0 || Math.abs(y)==127));
        if(changeCpSession) { session+=1L<<32; changeCpSession=false; }
        replaceInput(true);
        reports += down ? "D" : home ? "H" : back ? "B" : x>0 ? ">" : x<0 ? "<"
                : y>0 ? "v" : y<0 ? "^" : amount > 0 ? "R" : amount < 0 ? "L" : "U";
        return 0;
    }
    private int TccCarPlayNativeMethod_RequestUI(String name) { url = name; return 0; }
    // Mirror only the four fixed knob settings to the Rust host fixture.
    // Product code samples KitKat's system property area in its own process.
    static void set(String key, String value) {
        SystemProperties.set(key, value);
        if (!key.equals(MODE) && !key.equals("persist.danpung.knob.focus")
                && !key.equals("sys.danpung.diag") && !key.equals("sys.danpung.evm")) return;
        java.nio.file.Path root = java.nio.file.Paths.get(System.getenv("DANPUNG_HUB_HOST_MOCK"));
        try {
            java.nio.file.Path next = root.resolve(key + ".new");
            java.nio.file.Files.write(next, value.getBytes("UTF-8"));
            java.nio.file.Files.move(next, root.resolve(key), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException failed) { throw new AssertionError(failed); }
    }

    static void check(boolean value) { if (!value) throw new AssertionError(); }

    static String send(final String lease, final String data, final int uid, final Runnable beforeGo) throws Exception {
        final ByteArrayOutputStream reply = new ByteArrayOutputStream();
        final CountDownLatch closed = new CountDownLatch(1);
        LocalSocket.arm(uid, data, reply, closed, beforeGo);
        set(DEST, lease);
        check(closed.await(4,TimeUnit.SECONDS));
        set(DEST, "");
        return reply.toString("US-ASCII");
    }

    private static void press(Object svc, int key) {
        check(MapActions.key(svc,0,0,key,false));
        check(MapActions.key(svc,1,0,key,false));
    }

    private static void modes(MapActionsTest svc) {
        set("sys.danpung.evm","0");
        if (gpm) {
            set(MODE,"5");
            MapActions.service(svc);
            int[] keys=MapActions.registerGpmInput(svc,svc,MapActionsTest.class,STOCK);
            check(Arrays.equals(Arrays.copyOfRange(keys,9,11),new int[]{65536,23}));
            for (int mode:new int[]{5,6,7,9,10}) {
                set(MODE,""+mode);
                check(!MapActions.key(svc,0,0,223,false) && SystemProperties.get(KEY,"").endsWith(",unsupported"));
            }
            set(MODE,"8");
            check(!MapActions.key(svc,0,0,223,false));
            set(MODE,"3");
            press(svc,243); check(click==23);
            MapActions.stop(svc);
        }
        if (dipo) {
            // The OEM creates its CP receiver once, before opening the developer screen.
            set("sys.danpung.diag", "0");
            check(MapActions.knob(svc) == 0);
            set("sys.danpung.diag", "1");
            set(MODE,"0");
            boolean declared = MapActions.knob(svc) == 3;
            MapActions.attachCarPlayInput(svc, MapActionsTest.class,new Handler());
            reports="";
            check(!MapActions.key(svc,0,0,223,false) && reports.isEmpty());
            set(MODE,"3");
            boolean sent = MapActions.key(svc,0,0,223,false);
            if (!declared || !sent || !"RU".equals(reports))
                throw new AssertionError("dev at create then focus: "+declared+" "+reports+" "+SystemProperties.get(KEY,""));
            check(MapActions.key(svc,1,0,223,false));
            check(!MapActions.key(svc,0,0,223,true));
            set("sys.danpung.diag","0");
            check(!MapActions.key(svc,0,0,223,false) && "RU".equals(reports));
            set("sys.danpung.diag","1");
            MapActions.stop(svc);
            MapActions.attachCarPlayInput(svc, MapActionsTest.class,new Handler());
            reports="";
            for (int mode:new int[]{5,6,7,9}) {
                set(MODE,""+mode);
                press(svc,223);
                press(svc,224);
                press(svc,243);
            }
            check("vU^UDU>U<UDURULUBURULUHU".equals(reports));
            set(MODE,"10");
            press(svc,223); check(SystemProperties.get(KEY,"").endsWith(",mapin"));
            press(svc,224); check(SystemProperties.get(KEY,"").endsWith(",mapout"));
            press(svc,223); check(SystemProperties.get(KEY,"").endsWith(",mapbusy"));
            press(svc,243); // no unintended selection on the map
            active=false;
            check(!MapActions.key(svc,0,0,224,false));
            active=true;
            check(zoomSteps==3 && "vU^UDU>U<UDURULUBURULUHU".equals(reports));
            for (int mode:new int[]{2,8,11,19}) {
                set(MODE,""+mode);
                check(!MapActions.key(svc,0,0,224,false));
            }
            check("vU^UDU>U<UDURULUBURULUHU".equals(reports));
            MapActions.stop(svc);
        }
    }

    private static void changedDuringPress() {
        StringBuilder wrong=new StringBuilder();
        for(boolean lab:new boolean[]{false,true}){
            set("persist.danpung.knob.focus","1");
            set("sys.danpung.diag",lab ? "1" : "0");
            set("sys.danpung.evm","0");
            set(MODE, lab ? "3" : "0");
            MapActionsTest svc=new MapActionsTest();
            owner=svc;active=true;
            if (gpm) {
                MapActions.service(svc);
                check(MapActions.registerGpmInput(svc,svc,MapActionsTest.class,STOCK).length==11);
                for(int i=0;i<5;i++){
                    int downs=svc.downs, ups=svc.ups;
                    if(i==2)svc.slow=1001;
                    svc.swapWindow=i==3?1:0;
                    check(MapActions.key(svc,0,0,243,false)==(i!=3));
                    svc.swapWindow=i==4?1:0;
                    if(i==0)svc.mNativeInputSource+=1L<<32;
                    if(i==1)viewport=new Object();
                    svc.slow=0;
                    MapActions.key(svc,1,0,243,false);
                    svc.swapWindow=0;
                    if(svc.downs!=downs||svc.ups!=ups)wrong.append(" aa").append(i);
                    int after=svc.downs;
                    press(svc,243);
                    check(svc.downs==after+1);
                }
                MapActions.stop(svc);
            }
            if (dipo) {
                reports="";session=97;
                check(MapActions.knob(svc)==(lab?3:1));
                MapActions.attachCarPlayInput(svc,MapActionsTest.class,new Handler());
                check(MapActions.key(svc,0,0,243,false));
                session+=1L<<32;
                MapActions.key(svc,1,0,243,false);
                if(!reports.isEmpty())wrong.append(" cp");
                reports="";
                press(svc,243);check("DU".equals(reports));
                reports="";
                svc.changeCpSession=true;
                press(svc,243);
                check("D".equals(reports)); // the new session must not receive the old release
                press(svc,243);
                check("DDU".equals(reports));
                MapActions.stop(svc);
            }
        }
        if(wrong.length()!=0)throw new AssertionError("stale focus selected:"+wrong);
    }

    private static void sharedControl() {
        final String pref = "persist.danpung.knob.focus";
        MapActionsTest svc = new MapActionsTest();
        owner = svc;
        active = true;
        reports = "";
        turn = click = 0;
        set("sys.danpung.diag","0");
        set("sys.danpung.evm","0");
        set(KEY,"previous");
        // Neither an old lab mode nor a corrupt public value may claim a key.
        set(MODE,"10");
        for (String off : new String[]{"","0","on","2"," 1","1 "}) {
            set(pref,off);
            if (gpm) {
                MapActions.service(svc);
                check(MapActions.registerGpmInput(svc,svc,MapActionsTest.class,STOCK) == STOCK);
                check(!MapActions.key(svc,0,0,223,false));
            }
            if (dipo) check(MapActions.knob(svc) == 0);
            MapActions.stop(svc);
        }
        set(pref,"1");
        if (gpm) {
            int[] unknown = STOCK.clone();
            unknown[8] = -1;
            MapActions.service(svc);
            check(MapActions.registerGpmInput(svc,svc,MapActionsTest.class,unknown)==unknown);
            check(!MapActions.key(svc,0,0,223,false) && turn==0);
            MapActions.stop(svc);
        }
        for (int round=0; round<2; round++) {
            if (gpm) {
                // Ordinary mode can be enabled without opening the developer
                // screen. The old CP experiment must never take over here.
                MapActions.service(svc);
                int[] support=MapActions.registerGpmInput(svc,svc,MapActionsTest.class,STOCK);
                if (support.length!=11) throw new AssertionError("AA focus in normal mode: "+support.length);
                for (int key : new int[]{24,25,26,91,232,235,236,237,238,260}) {
                    check(!MapActions.key(svc,0,0,key,false));
                    check(!MapActions.key(svc,1,0,key,false));
                }
                check(!MapActions.key(svc,0,0,223,true));
                active=false;
                check(!MapActions.key(svc,0,0,223,false));
                active=true;
                press(svc,223); check(turn == 1);
                press(svc,224); check(turn == 0);
                click=0;
                press(svc,243);
                check(click == 23 && svc.downs == round+1 && svc.ups == round+1);
                check(MapActions.key(svc,0,0,243,false));
                set(pref,"0");
                check(!MapActions.key(svc,1,0,243,false) && svc.downs == round+1);
                check(!MapActions.key(svc,0,0,224,false));
                set(pref,"1");
                MapActions.stop(svc);
            }
            if (dipo) {
                check(MapActions.knob(svc) == 1);
                MapActions.attachCarPlayInput(svc,MapActionsTest.class,new Handler());
                reports="";
                press(svc,223); press(svc,224); press(svc,243);
                check("RULUDU".equals(reports));
                active=false;
                check(!MapActions.key(svc,0,0,224,false));
                active=true;
                for (int code : new int[]{24,25,26,91,232,235,236,237,238,260})
                    check(!MapActions.key(svc,0,0,code,false));
                check(!MapActions.key(svc,0,0,223,true) && "RULUDU".equals(reports));
                check(MapActions.key(svc,0,0,243,false));
                set(pref,"0");
                check(!MapActions.key(svc,1,0,243,false));
                check(!MapActions.key(svc,0,0,223,false) && "RULUDU".equals(reports));
                set(pref,"1");
                check("previous".equals(SystemProperties.get(KEY,"")));
                MapActions.stop(svc);
                check(!MapActions.key(svc,0,0,223,false));
            }
        }
        if (gpm) {
            set("sys.danpung.diag","1");
            set(MODE,"0");
            MapActions.service(svc);
            MapActions.registerGpmInput(svc,svc,MapActionsTest.class,STOCK);
            press(svc,223); check(turn==1);
            set(MODE,"10");
            press(svc,224); check(turn==0); // a CP-only lab test leaves AA focus enabled
            press(svc,223); check(turn==1);
            set(MODE,"1");
            press(svc,224); check(turn==1 && SystemProperties.get(KEY,"").endsWith(",input"));
            set(MODE,"0");
            press(svc,224); check(turn==0);
            MapActions.stop(svc);
        }
    }

    public static void main(String[] args) throws Exception {
        gpm = args.length == 0 || (args.length == 1 && "aa".equals(args[0]));
        dipo = args.length == 0 || (args.length == 1 && "cp".equals(args[0]));
        if (!gpm && !dipo) throw new IllegalArgumentException("expected aa, cp or no argument");
        MapActionsTest svc = new MapActionsTest();
        owner = svc;
        if (gpm) {
            MapActions.service(svc);
            check(MapActions.registerGpmInput(svc, svc, MapActionsTest.class, STOCK) == STOCK);
            check(!MapActions.key(svc,0,0,223,false));
            set(MODE,"1");
            // A stale lab value cannot take input if development is off.
            check(!MapActions.key(svc,0,0,223,false) && SystemProperties.get(KEY,"").isEmpty());
            set("sys.danpung.diag", "1");
            check(MapActions.key(svc,0,0x180000,223,false));
            check(SystemProperties.get(KEY,"").matches("aa,223,down,[0-9]+,input"));
            check(MapActions.key(svc,1,0x182000,223,false));
            String last = SystemProperties.get(KEY,"");
            for (int k : new int[]{24,25,26,91,232,235,236,237,238,260})
                check(!MapActions.key(svc,0,0,k,false) && last.equals(SystemProperties.get(KEY,"")));
            set(MODE,"3");
            check(MapActions.key(svc,0,0,223,false) && SystemProperties.get(KEY,"").endsWith(",reconnect"));
            check(MapActions.key(svc,1,0,223,false) && svc.downs == 0);
            int[] wrong = STOCK.clone();
            wrong[8]++;
            check(MapActions.registerGpmInput(svc, svc, MapActionsTest.class, wrong) == wrong);
            set(MODE,"0");
            check(Arrays.equals(MapActions.registerGpmInput(svc, svc, MapActionsTest.class, STOCK),
                    new int[]{88,87,84,91,65538,126,127,65537,65540,65536,23}));
            check(!MapActions.key(svc,0,0,223,false));
            set(MODE,"2");
            check(!MapActions.key(svc,0,0,223,false) && !MapActions.key(svc,0,0,224,false));
            check(!MapActions.key(svc,0,0,243,false) && !MapActions.key(svc,1,0,243,false));
            check(!MapActions.key(svc,0,0,223,true) && svc.downs == 0 && svc.ups == 0);
            // Keep the AA focus click release and rejection tests as well.
            set(MODE,"3");
            svc.firstStatus = -18;
            check(MapActions.key(svc,0,0,243,false) && MapActions.key(svc,1,0,243,false)
                    && SystemProperties.get(KEY,"").endsWith(",unbound") && svc.ups == 0);
            svc.firstStatus = 0;
            svc.releaseStatus = -1;
            check(MapActions.key(svc,0,0,243,false) && MapActions.key(svc,1,0,243,false)
                    && SystemProperties.get(KEY,"").endsWith(",partial") && svc.ups == 1);
            svc.releaseStatus = 0;
            // Non-EV connections never use a station worker or click.
            set(MODE,"4");
            check(!MapActions.key(svc,0,0,243,false) && !MapActions.key(svc,1,0,243,false));
            check(SystemProperties.get("sys.danpung.pick","").isEmpty());
            set("sys.danpung.evm","1");
            set(MODE, "3");
            // Focus is available even when the connection started in mode 0.
            svc.firstStatus = -18;
            check(MapActions.key(svc,0,0x20000,224,false) && turn == 0 && SystemProperties.get(KEY,"").endsWith(",unbound"));
            svc.firstStatus = 0;
            check(MapActions.key(svc,0,0x180000,223,false) && turn == 1);
            check(MapActions.key(svc,1,0x182000,223,false) && turn == 1);
            check(MapActions.key(svc,0,0x280000,224,false) && turn == -1);
            check(MapActions.key(svc,1,0x282000,224,false) && turn == -1);
            check(MapActions.key(svc,0,0x180000,223,false) && turn == 0);
            for(int f : new int[]{0x20,0x80,0x4000,-1})
                check(!MapActions.key(svc,0,f,223,false) && turn == 0);
            active = false;
            check(!MapActions.key(svc,0,0x180000,223,false) && turn == 0);
            active = true;
            check(MapActions.registerGpmInput(svc, svc, MapActionsTest.class, STOCK).length == 11);
            check(MapActions.key(svc,0,0x20000,224,false) && turn == -2);
            check(MapActions.key(svc,1,0x22000,224,false) && turn == -2
                    && SystemProperties.get(KEY,"").endsWith(",rotate"));
            check(MapActions.key(svc,0,0,243,false));
            check(MapActions.key(svc,1,0,243,false) && click == 23);
            check(SystemProperties.get(KEY,"").endsWith(",click"));
            set("sys.danpung.near","0123456789abcdef");
            set(MODE, "4");
            check(MapActions.key(svc,0,0,243,false));
            check(!MapActions.key(svc,1,0x20,243,false));
            check(!SystemProperties.get(KEY,"").endsWith(",near"));
            check(MapActions.key(svc,0,0,243,false) && MapActions.key(svc,1,0,243,false));
            check(SystemProperties.get(KEY,"").matches("aa,243,up,[0-9]+,near"));
            check(MapActions.key(svc,0,0,223,false));
            check(SystemProperties.get("sys.danpung.pick","").matches("0123456789abcdef:aa,243,up,[0-9]+,near"));
            // An old press cannot pick the manager's replacement query, even
            // when it uses the same mode. Two elapsed-time low words can match.
            String previousPick = SystemProperties.get("sys.danpung.pick","");
            check(MapActions.key(svc,0,0,243,false));
            set("sys.danpung.near","fedcba9876543210");
            MapActions.key(svc,1,0,243,false);
            boolean pickedAnother=!previousPick.equals(SystemProperties.get("sys.danpung.pick",""));
            set(MODE,"3");
            check(MapActions.key(svc,0,0,243,false));
            int presses=svc.downs;
            android.os.SystemClock.T+=(1L<<32)+10;
            MapActions.key(svc,1,0,243,false);
            boolean ancient=presses!=svc.downs;
            svc.loseScreen=true;
            int beforeTurn=turn;
            MapActions.key(svc,0,0x180000,223,false);
            svc.loseScreen=false;
            active=true;
            boolean staleTurn=turn!=beforeTurn;
            set(MODE, "0");
            String late=send("aa.cafe456789abcdef","go 41\n",0,new Runnable(){
                public void run() { set("sys.danpung.diag","0"); }
            });
            set("sys.danpung.diag","1");
            if (staleTurn || pickedAnother || ancient || frame!=null || !"ready\nstale\n".equals(late))
                throw new AssertionError("stale turn="+staleTurn+" picked new request="+pickedAnother
                        +" expired click="+ancient+" dev-off delivery="+late.trim());
            check(send("aa.0123456789abcdef","go 41\n",0,null).equals("ready\nsent\n"));
            check(Arrays.equals(frame, new byte[]{(byte)128,1,8,1,18,11,'g','e','o',':','0',',','0','?','q','=','A'}));
            frame=null;
            check(send("aa.0123456789abcde0","go 41\n",1000,null).equals("") && frame == null);
            check(send("aa.0123456789abcde1","go 41\n",0, new Runnable(){public void run(){channel++;}})
                    .equals("ready\nstale\n") && frame == null);
            StringBuilder stale=new StringBuilder();
            for(int i=0;i<3;i++){
                svc.slow=i==0?1200:i==1?1201:0;
                svc.swapWindow=i==2?1:0;
                String result=send("aa.0123456789abcda"+i,"go 41\n",0,null);
                if(!result.equals(i==0?"ready\nsent\n":"ready\nstale\n")|| (frame!=null)!=(i==0))
                    stale.append(' ').append(i).append(' ').append(result.trim());
                svc.slow=svc.swapWindow=0;
                frame=null;
            }
            if(stale.length()>0)throw new AssertionError("stale AA foreground:"+stale);
            channel=0;
            check(send("aa.0123456789abcde2","go 41\n",0,null).equals("notopen\n"));
            for(String reason:new String[]{"notready","disabled","register","classic","owner"}){
                channel-=1;
                if(channel==-1)channel=-2;
                check(send("aa.0123456789abcdf"+(-channel),"go 41\n",0,null).equals(reason+"\n") && frame==null);
            }
            MapActions.stop(svc);
        }
        if (!gpm) {
            // A restored DiPO runs without any preceding GPM callbacks.
            set("sys.danpung.diag","1");
            set("sys.danpung.evm","1");
        }
        if (dipo) {
            set(MODE, "3");
            check(MapActions.knob(svc) == 3);
            MapActions.attachCarPlayInput(svc, MapActionsTest.class, new Handler());
            // Delayed end of the previous phone, including one before status publication.
            attached = true;
            MapActions.cpEnded(svc);
            MapActions.cpEnded(svc);
            check(MapActions.key(svc,0,0,223,false) && reports.equals("RU"));
            check(MapActions.key(svc,0,0,243,false) && MapActions.key(svc,1,0,243,false));
            check(reports.equals("RUDU"));
            set(MODE,"2");
            check(!MapActions.key(svc,0,0,223,false));
            session=0;
            set(MODE,"3");
            check(!MapActions.key(svc,0,0,243,false));
            set(MODE,"2");
            active = false;
            check(send("cp.0123456789abcde7","go 41\n",0,null).equals("nosession\n") && url == null);
            session=1L;
            active=true;
            check(send("cp.0123456789abcde8","go 41\n",0,new Runnable(){public void run(){session+=1L<<32;}})
                    .equals("ready\nstale\n") && url == null);
            active=false;
            check(send("cp.0123456789abcde3","go 41\n",0,null).equals("ready\nstale\n") && url == null);
            check(send("cp.0123456789abcde4","go eab0802026\n",0,new Runnable(){public void run(){active=true;}})
                    .equals("ready\nsent\n") && "https://maps.apple.com/directions?destination=%EA%B0%80%20%26&mode=driving".equals(url));
            url=null;
            int variant=0;
            for(String[] choice:new String[][]{{"gg","comgooglemaps://?daddr=%EA%B0%80%20%26&directionsmode=driving"},
                    {"nm","nmap://search?query=%EA%B0%80%20%26&appname=kr.danpung.manager"},
                    {"kk","kakaomap://search?q=%EA%B0%80%20%26"}}) {
                check(send("cp.0123456789abcd1"+variant++,choice[0]+" eab0802026\n",0,null).equals("ready\nsent\n")
                        && choice[1].equals(url));
                url=null;
            }
            Handler.delay=1200;
            check(send("cp.0123456789abcde9","go 41\n",0,null).equals("ready\nsent\n")
                    && "https://maps.apple.com/directions?destination=A&mode=driving".equals(url));
            url=null;
            Handler.delay=1201;
            check(send("cp.0123456789abcdea","go 41\n",0,null).equals("ready\nstale\n") && url==null);
            Handler.delay=0;
            check(send("cp.0123456789abcdeb","go 41\n",0,new Runnable(){
                public void run() { set("sys.danpung.evm","0"); }
            }).equals("ready\nstale\n") && url==null);
            set("sys.danpung.evm","1");
            MapActions.attachCarPlayInput(svc, MapActionsTest.class, new Handler());
            check(send("cp.0123456789abcde5","go c0\n",0,null).equals("ready\nfailed\n") && url == null);
            check(send("cp.0123456789abcde6","go 41\n",0,new Runnable(){public void run(){MapActions.stop(owner);}})
                    .equals("ready\nstale\n") && url == null);
            set(MODE,"3");
            MapActions.attachCarPlayInput(svc, MapActionsTest.class, new Handler());
            attached = false;
            replaceDuringEnd = true;
            MapActions.cpEnded(svc);
            replaceDuringEnd = false;
            check(MapActions.key(svc,0,0,223,false));
            MapActions.cpEnded(svc);
            check(!MapActions.key(svc,0,0,223,false));
        }
        // A key-down can terminate or re-register a reused endpoint before
        // the native method returns. The new service never owned that press.
        set("sys.danpung.evm","0");
        set(MODE,"3");
        if (gpm) {
            MapActions.service(svc);
            MapActions.registerGpmInput(svc,svc,MapActionsTest.class,STOCK);
            int upsBefore = svc.ups;
            svc.replaceAtDown = true;
            press(svc,243);
            boolean staleAa = svc.ups != upsBefore || !"new-owner".equals(SystemProperties.get(KEY,""));
            MapActions.service(svc);
            press(svc,243);
            check(svc.ups == upsBefore+1 && click == 23);
            MapActions.stop(svc);
            if (staleAa) throw new AssertionError("retired AA release");
        }
        if (dipo) {
            set(MODE,"3");
            check(MapActions.knob(svc) == 3);
            MapActions.attachCarPlayInput(svc,MapActionsTest.class,new Handler());
            reports = "";
            svc.replaceAtDown = true;
            check(MapActions.key(svc,0,0,223,false));
            boolean staleCp = !"R".equals(reports) || !"new-owner".equals(SystemProperties.get(KEY,""));
            if (staleCp) throw new AssertionError("retired CP release "+reports);
            check(MapActions.key(svc,0,0,224,false) && "RLU".equals(reports));
            MapActions.stop(svc);
        }
        modes(svc);

        // A synchronous input callback may process another key on the same
        // service. Keep the newer report, but still release both OEM keys.
        set(MODE,"3");
        if (gpm) {
            MapActions.service(svc);
            MapActions.registerGpmInput(svc,svc,MapActionsTest.class,STOCK);
            svc.rotateDuringClick = true;
            int upsBefore = svc.ups;
            press(svc,243);
            check(svc.ups==upsBefore+1);
            String latestAa = SystemProperties.get(KEY,"");
            MapActions.stop(svc);
            if (!latestAa.matches("aa,224,down,[0-9]+,rotate")) throw new AssertionError("late AA click "+latestAa);
        }
        if (dipo) {
            check(MapActions.knob(svc) == 3);
            MapActions.attachCarPlayInput(svc,MapActionsTest.class,new Handler());
            svc.rotateDuringClick = true;
            reports = "";
            press(svc,243);
            String latestCp = SystemProperties.get(KEY,"");
            MapActions.stop(svc);
            if (!latestCp.matches("cp,224,down,[0-9]+,rotate") || !"LUDU".equals(reports))
                throw new AssertionError("late CP click "+latestCp+" reports="+reports);
        }
        sharedControl();
        changedDuringPress();
        System.out.println("map actions: logical keys, DCore lease and guarded " + (gpm && dipo ? "AA/CP" : gpm ? "AA" : "CP") + " output passed");
    }
}
