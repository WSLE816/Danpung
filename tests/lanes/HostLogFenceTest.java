// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.NativeFiles;

import android.os.FileObserver;
import android.os.SystemProperties;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Real marker files, Android events delivered independently of the watcher thread. */
public final class HostLogFenceTest {
    private static int checks;

    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
        checks++;
    }

    private static void until(BooleanSupplier condition, String message) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(2);
        check(condition.getAsBoolean(), message);
    }

    private static void set(DanpungLog log, String name, Object value) throws Exception {
        Field field = DanpungLog.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(log, value);
    }

    private static void put(Path path, String text) throws Exception {
        Path tmp = path.resolveSibling("request.tmp");
        Files.write(tmp, (text + "\n").getBytes(StandardCharsets.US_ASCII));
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String read(Path path) {
        try { return new String(Files.readAllBytes(path), StandardCharsets.US_ASCII); }
        catch (Exception missing) { return ""; }
    }

    private static void exercise(boolean denied) throws Exception {
        Path folder = Files.createTempDirectory("danpung-fence-");
        final Path marker = folder.resolve("log-fence");
        final Path epoch = folder.resolve("log-generation");
        final Path ack = folder.resolve("ack");
        // File.renameTo replaces the prior ACK on Android and Linux. Windows
        // requires the consumer to remove that file after verifying it.
        boolean consume = File.separatorChar == '\\';
        Constructor<DanpungLog> ctor = DanpungLog.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        final DanpungLog log = ctor.newInstance();
        set(log, "started", "88");
        set(log, "ack", ack.toFile());
        set(log, "watched", true);
        FileObserver.denied = denied;
        SystemProperties.P.put("persist.danpung.log", 1);
        SystemProperties.P.put("sys.danpung.accstop", 0);
        check(DanpungLog.on(), "initial log gate");
        put(epoch, "4 ready manual");
        Thread worker = new Thread(new Runnable() {
            public void run() { log.monitor(epoch.toFile(), marker.toFile()); }
        });
        worker.setDaemon(true);
        worker.start();
        try {
            until(() -> read(ack).equals("4 ready manual 88 0 0\n"), "initial generation");
            FileObserver obs = FileObserver.last;
            check((obs == null) == denied, "watch registration result");
            if (obs != null) {
                check((obs.mask & FileObserver.MOVED_TO) != 0, "missing rename");
                check(new File(obs.directory).equals(folder.toFile()), "wrong watch target");
                obs.onEvent(FileObserver.MOVED_TO, null);
                obs.onEvent(FileObserver.MOVED_TO, "log-fence.tmp");
            }
            synchronized (DanpungLog.WRITER) {
                put(marker, "5 rotate always");
                if (obs != null) {
                    obs.onEvent(FileObserver.MOVED_TO, "log-fence");
                    obs.onEvent(FileObserver.CLOSE_WRITE, "log-fence");
                }
                until(() -> worker.getState() == Thread.State.BLOCKED, "writer lock not reached");
                check(read(ack).equals("4 ready manual 88 0 0\n"), "ACK before close");
                if (consume) Files.delete(ack);
                DanpungLog.fileClosed(true);
            }
            until(() -> read(ack).equals("5 rotate always 88 1 0\n"), "rotated receipt");
            check("danpung-lane.log.g5".equals(DanpungLog.fileName()), "generation not switched");
            if (consume) Files.delete(ack);
            put(marker, "6 lost manual");
            until(() -> read(ack).equals("6 lost manual 88 1 0\n"), "dropped event");
            check(DanpungLog.on(), "enabled after barrier");
            int previous = DanpungLog.generation();
            SystemProperties.P.put("sys.danpung.accstop", 1);
            SystemProperties.P.put("persist.danpung.log", 0);
            // No simulated cache time elapses. The monitor must notice the new log gate.
            until(() -> !DanpungLog.on(), "logging continued while parked");
            SystemProperties.P.put("sys.danpung.accstop", 0);
            SystemProperties.P.put("persist.danpung.log", 1);
            until(() -> DanpungLog.on(), "missed resume");
            check(DanpungLog.generation() == previous + 1, "wrong resume generation");
            synchronized (DanpungLog.WRITER) {
                DanpungLog.fileClosed(false);
                put(marker, "7 retry manual");
                if (obs != null) obs.onEvent(FileObserver.MOVED_TO, "log-fence");
            }
            until(() -> "danpung-lane.log.g7".equals(DanpungLog.fileName()), "fault fence not consumed");
            check(read(ack).equals("6 lost manual 88 1 0\n"), "faulty write acknowledged");
            if (consume) Files.delete(ack);
            synchronized (DanpungLog.WRITER) { DanpungLog.fileClosed(true); }
            until(() -> read(ack).equals("7 retry manual 88 2 0\n"), "retry did not complete");

            // The Android test clock is frozen. A RAM-only grant must follow the
            // actual supply state even when the 2 s hot-path lease has time left.
            SystemProperties.P.put(DanpungLog.KEY, 0);
            SystemProperties.P.put("sys.danpung.recent", 1);
            DanpungLog.reset();
            check(!DanpungLog.on() && DanpungLog.metrics(), "RAM active before ACC stop");
            int generation = DanpungLog.generation();
            SystemProperties.P.put("sys.danpung.accstop", 1);
            until(() -> !DanpungLog.metrics(), "RAM grant survived ACC stop");
            SystemProperties.P.put("sys.danpung.accstop", 0);
            until(() -> DanpungLog.metrics(), "RAM grant missed resume");
            SystemProperties.P.put("sys.danpung.recent", 0);
            until(() -> !DanpungLog.metrics(), "RAM-only collection did not stop");
            check(!DanpungLog.on() && DanpungLog.generation() == generation, "RAM change cannot create a file epoch");
        } finally {
            worker.interrupt();
            worker.join(3000);
            check(!worker.isAlive() && FileObserver.last == null, "watch still active");
            for (Path p : new Path[] {marker, epoch, ack, folder.resolve("ack.tmp"), folder.resolve("request.tmp"), folder}) Files.deleteIfExists(p);
        }
    }

    private static void expiry() {
        long saved=android.os.SystemClock.T;
        try {
            for(long at:new long[]{0L,4294967280L,139000000000000L}) {
                android.os.SystemClock.T=at;
                DanpungLog.reset();
                SystemProperties.P.put(DanpungLog.KEY,0);
                SystemProperties.P.put("sys.danpung.recent",1);
                SystemProperties.P.put("sys.danpung.accstop",0);
                check(!DanpungLog.on() && DanpungLog.metrics(),"start recent");
                int was=DanpungLog.generation();
                SystemProperties.P.put(DanpungLog.KEY,1);
                android.os.SystemClock.T=at+1999;
                check(!DanpungLog.on() && DanpungLog.metrics(),"last cached tick");
                android.os.SystemClock.T=at+2000;
                check(DanpungLog.on() && DanpungLog.generation()==was+1,"exact renewal");
                SystemProperties.P.put(DanpungLog.KEY,0);
                android.os.SystemClock.T=at;
                check(!DanpungLog.on() && DanpungLog.metrics(),"backwards clock forces new sample");
            }
        } finally {
            android.os.SystemClock.T=saved;
            DanpungLog.reset();
        }
    }

    private static void recentMetrics() throws Exception {
        SystemProperties.P.put(DanpungLog.KEY, 0);
        SystemProperties.P.put("sys.danpung.recent", 1);
        SystemProperties.P.put("sys.danpung.accstop", 0);
        DanpungLog.reset();
        int generation = DanpungLog.generation();
        check(!DanpungLog.on() && DanpungLog.metrics(), "RAM and ordinary gates must be independent");
        check(!DanpungLog.developer(), "diagnostic mode must stay off");
        android.util.Log.LINES.clear();
        DanpungLane.note("aa", "not an approved observation");
        DanpungLog.i("DanpungLane", "private free text");
        check(android.util.Log.LINES.isEmpty(), "generic log path still disabled");
        String guard = "aactl v=1 seq=14 ev=13 a=6 b=4 c=4731 d=3601";
        DanpungLane.metric("aa", guard);
        DanpungLog.cpStop(3, 2);
        check(android.util.Log.LINES.size() == 2, "guard and CP stop reach health reader");
        check(android.util.Log.LINES.get(0).contains("dp src=aa aactl v=1 seq=")
                && android.util.Log.LINES.get(0).endsWith(" ev=13 a=6 b=4 c=4731 d=3601"), "typed guard");
        check(android.util.Log.LINES.get(1).contains("cpdiag v=1 seq="), "typed CP observation");
        check(DanpungLog.generation() == generation, "no file generation change");
        String before = android.util.Log.LINES.get(1);
        int seq = Integer.parseInt(before.split("seq=")[1].split(" ")[0]);
        for (int x : new int[]{Integer.MIN_VALUE, -1, 0, 9, Integer.MAX_VALUE}) {
            DanpungLog.cpStop(x, 1);
            DanpungLog.cpStop(8, x);
        }
        DanpungCpInput.record(999,1,2,3);
        check(android.util.Log.LINES.size() == 2,"invalid diagnostic consumes no row");
        byte[] full=new byte[81];
        full[0]=(byte)0xf1;
        full[1]=16;
        full[3]=full[4]=0x2a;
        java.util.Arrays.fill(full,19,67,(byte)1);
        DanpungCpInput.frameBytes(full,1);
        DanpungLog.cpStop(8,8);
        check(android.util.Log.LINES.size() == 4
                && android.util.Log.LINES.get(2).endsWith("seq="+(seq+1)+" stage=6 lanes=16 directions=48 recommended=6 gate=1")
                && android.util.Log.LINES.get(3).endsWith("seq="+(seq+2)+" stage=3 at=8 reason=8"),
                "CP stages share one sequence");
        full[22]=(byte)0xff;
        for (byte[] invalid : new byte[][]{null,new byte[0],new byte[66],full}) {
            DanpungCpInput.frameBytes(invalid, -1);
            check(android.util.Log.LINES.get(android.util.Log.LINES.size()-1).endsWith(" stage=3 at=8 reason=8"),
                    "invalid input reports only numeric reason");
        }
        check(android.util.Log.LINES.size()==8, "one row per rejected observation");
        android.util.Log.LINES.subList(2,8).clear();
        SystemProperties.P.put("sys.danpung.accstop", 1);
        DanpungLog.reset();
        check(!DanpungLog.metrics(), "standby");
        SystemProperties.P.put("sys.danpung.accstop", 0);
        SystemProperties.P.put("sys.danpung.recent", 0);
        DanpungLog.reset();
        DanpungLane.metric("aa", guard);
        check(android.util.Log.LINES.size() == 2, "inactive DHealth suppresses typed observations");
    }

    /** Use a real state frame so the memory-only gate also covers the hot AA diagnostics. */
    private static void navigationMetrics(boolean enabled) {
        android.util.Log.LINES.clear();
        Object receiver = new Object() {
            private final Object mClusterService = new HostCpStandardTest.FakeCluster();
        };
        boolean saved = DanpungGuide.noHandler;
        byte[] lane = new NavigationMessageTest.Wire().message(1,
                new NavigationMessageTest.Wire().integer(1, 1).integer(2, 1).bytes()).bytes();
        byte[] state = NavigationMessageTest.state(NavigationMessageTest.step(3, "PRIVATE_TURN", lane));
        try {
            DanpungGuide.noHandler = true;
            NavigationMessageTest.bridgeCommit(receiver, DanpungNav.STATE_KIND, state);
            DanpungNavBridge.in(receiver, "", 2, 3, 0, 0);
            DanpungNavBridge.in(receiver, "", DanpungNav.STATE_KIND, DanpungNav.END,
                    state.length, NavigationMessageTest.crc(state));
            int diag = 0, lanes = 0, main = 0;
            for (String line : android.util.Log.LINES) {
                check(!line.contains("PRIVATE_TURN"), "instruction must not reach diagnostics");
                if (line.startsWith("I/DanpungLane: dp src=aa navdiag v=1 seq=")) diag++;
                if (line.startsWith("I/DanpungLane: dp src=aa navlane v=1 seq=")) lanes++;
                if (line.startsWith("I/DanpungLane: dp src=aa navmain v=1 seq=")) main++;
            }
            int expected = enabled ? 1 : 0;
            check(diag == expected && lanes == expected && main == expected,
                    "AA diagnostics " + enabled + " " + diag + "/" + lanes + "/" + main);
        } finally {
            DanpungGuide.noHandler = saved;
            DanpungNav.end(receiver);
            android.util.Log.LINES.clear();
        }
    }

    private static void diagnosticSnapshots() throws Exception {
        Path app = Files.createTempDirectory("danpung-cards-").toRealPath();
        Path files = app.resolve("files"), target = files.resolve("current"), backup = files.resolve("prior");
        Path tmp = files.resolve("staging");
        try {
            File dir = DanpungLog.privateFolder(app.toString());
            check(dir != null, "private diagnostic directory");
            check(DanpungLog.snapshot(dir, "current", "staging", null, "first", false), "initial snapshot");
            for (String[] pair : new String[][] {{"staging","staging"},{"current","prior"},{"staging","current"}})
                check(!DanpungLog.snapshot(dir,"current",pair[0],pair[1],"rejected",false)
                        && "first".equals(new String(Files.readAllBytes(target),"US-ASCII"))
                        && !Files.exists(backup) && !Files.exists(tmp), "publication requires distinct names");
            Files.createDirectory(tmp);
            check(!DanpungLog.snapshot(dir, "current", "staging", "prior", "blocked", false)
                    && !Files.exists(backup) && Files.isRegularFile(target), "invalid staging never rotates");
            Files.delete(tmp);
            check(DanpungLog.snapshot(dir, "current", "staging", "prior", "second", true), "rotate and sync");
            check("first".equals(new String(Files.readAllBytes(backup), "US-ASCII"))
                    && "second".equals(new String(Files.readAllBytes(target), "US-ASCII"))
                    && !Files.exists(tmp), "complete files retained");
            if (File.separatorChar == '/') {
                Files.createSymbolicLink(tmp, target);
                check(!DanpungLog.snapshot(dir, "current", "staging", null, "third", false)
                        && Files.isSymbolicLink(tmp) && Files.isRegularFile(target), "reject staging symlink");
            }
        } finally {
            Files.deleteIfExists(tmp);
            Files.deleteIfExists(backup);
            Files.deleteIfExists(target);
            Files.deleteIfExists(files);
            Files.deleteIfExists(app);
        }
    }

    public static final class PacketProbe {
        int traversals, types, values, id;
        public PacketProbe getItemGroup() { return this; }
        public int getItemCnt() { return 41; }
        public PacketProbe getObjItem(int i) {
            traversals++;
            id = i == 40 ? 17 : i == 1 ? 1 : i == 2 ? 2 : 0;
            return this;
        }
        public int getItemId() { return id; }
        public int getItemParamType() { types++; return id == 2 ? 10 : 8; }
        public int[] getItemIntArray() { values++; return new int[]{id==1 ? 1 : 33}; }
    }

    private static void ownerPacketReads() {
        DanpungCpRoute.reset();
        android.util.Log.LINES.clear();
        PacketProbe p = new PacketProbe();
        DanpungCpRoute.route(p);
        check(p.traversals==41 && p.types==41 && p.values==2,"single pass across the chunk boundary");
        String observed = android.util.Log.LINES.toString();
        check(observed.contains(" stage=12 msg=1 n=41 ") && observed.contains(" stage=7 msgs=1 items=41 ")
                && observed.contains(" total=33 "),"type and value evidence "+observed);
        p = new PacketProbe();
        DanpungCpRoute.laneGuidance(p);
        check(p.traversals==41 && p.types==3 && p.values==1,"only typed lane descriptions are inspected");
        DanpungCpRoute.reset();
        android.util.Log.LINES.clear();
    }

    private static void accessoryMetrics() {
        int generation = DanpungLog.generation();
        android.util.Log.LINES.clear();
        check(!DanpungIapMetric.enabled(true), "parked iAP2 with recording off");
        DanpungCpInput.submit();
        check(android.util.Log.LINES.isEmpty(), "no parked iAP2 evidence");
        SystemProperties.P.put("sys.danpung.accstop", 0);
        DanpungLog.reset();
        check(DanpungIapMetric.enabled(true) && !DanpungIapMetric.enabled(false), "recent iAP2 only");
        DanpungCpInput.capBuilt(1);
        DanpungCpInput.iapEntry(122, new Object());
        DanpungCpInput.laneRaw(1,1,1,new int[] {42,32767,-50000},1,3,null,0,2,true);
        check(android.util.Log.LINES.size() == 3, "two accessory lines and one DiPO observation");
        check(android.util.Log.LINES.get(0).contains(" stage=1 event=1 value=1 ids=3 limit=64 slots=1 result=1"),
                "accessory capability");
        check(android.util.Log.LINES.get(1).contains(" stage=2 boundary=1 code=122 object=3 ready=-1"),
                "accessory input");
        check(android.util.Log.LINES.get(2).contains(" na=3 a0=32766 a1=-32768 a2=32767 nh=2 h0=32767 h1=32767 h2=32767 ok=1"),
                "missing angles must differ from saturated live values");
        DanpungCpInput.laneData(new int[2],new int[3],1);
        DanpungCpInput.laneEmit(1);
        check(android.util.Log.LINES.size()==3,"unpaired lane read is silent");
        DanpungCpInput.laneBegin();
        DanpungCpInput.laneData(new int[2],new int[3],1);
        DanpungCpInput.laneEmit(1);
        DanpungCpInput.laneEmit(1);
        DanpungCpInput.laneBegin();
        DanpungCpInput.laneEmit(2);
        DanpungCpInput.capOff();
        DanpungCpInput.submit();
        check(android.util.Log.LINES.size()==7,"one observation per hook");
        check(android.util.Log.LINES.get(3).contains("stage=5 index=1 status=1 angles=2 highlights=3"),
                "lane scalars only");
        check(android.util.Log.LINES.get(4).contains("stage=5 index=2 status=-1 angles=-1 highlights=-1"),
                "no reuse on early return");
        check(android.util.Log.LINES.get(5).contains("stage=1 event=1 value=0 ids=0 limit=0 slots=0 result=1"),
                "capability off");
        check(android.util.Log.LINES.get(6).contains("stage=1 event=2 value=-1 ids=-1 limit=-1 slots=-1 result=-1"),
                "submission receipt");
        check(DanpungLog.generation() == generation, "iAP2 cannot advance file generation");
    }

    private static void writerIds()throws Exception{
        byte[] row="123 (thread ) name) S 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 49870563 23".getBytes("US-ASCII");
        for(String pkg:new String[]{"com.google.android.projection.sink","com.daudio.app.dipo","com.mnsoft.navi"}){
            for(String ending:new String[]{"","\0","\0abc",":sub\0","aa"}){
                byte[] command=(pkg+ending).getBytes("US-ASCII");
                String[] fields=kr.danpung.dnative.DLanesBridge.writer(command,row);
                check(ending.equals("aa") ? fields==null :
                    java.util.Arrays.equals(fields,new String[]{pkg,"123","49870563"}),"writer name");
            }
        }
        byte[] apk="com.mnsoft.navi".getBytes("US-ASCII");
        check(kr.danpung.dnative.DLanesBridge.writer(apk,java.util.Arrays.copyOf(row,row.length-3))==null,"partial start time");
        File proc=new File("/proc/self");
        if(proc.isDirectory()) {
            byte[] actual=NativeFiles.prefix(new File(proc,"stat"),1024);
            String[] fields=kr.danpung.dnative.DLanesBridge.writer(apk,actual);
            String stat=new String(actual,"US-ASCII");
            check(fields!=null&&fields[1].equals(stat.substring(0,stat.indexOf(' ')))&&
                fields[2].equals(stat.substring(stat.lastIndexOf(") ")+2).split(" +")[19]),"stat fields on Linux");
        }
    }

    private static void laneLines() {
        int[] w = new int[128];
        java.util.Arrays.fill(w,0);
        for(int code=-1;code<=4;code++) {
            w[0]=code; w[1]=4;
            String why = code==1 ? "skip-superseded" : code==2 || code==3 ? "stock-slot" :
                    code<0 ? "error" : "send";
            check(("gate="+why+" src=phone n=4").equals(
                    kr.danpung.dnative.DLanesBridge.line(165,w,0,2)), "phone result "+code);
        }
        for(int code=-3;code<=4;code++) for(int blocked=0;blocked<2;blocked++) {
            w[0]=code; w[1]=blocked;
            String why = code==-3?"error":code==-2?"noproj":code==1?"aa-stock":"phone";
            String action = code < -1 ? "pass" : blocked!=0 ? "block" : code>=3?"clear":"pass";
            check(("src=phone act="+action+" k=-1 why="+why+" M=- ad=-1 ep=-1/0").equals(
                    kr.danpung.dnative.DLanesBridge.line(165,w,0,3)), "stock result "+code+"/"+blocked);
        }
        w[0]=8; w[1]=-1; w[2]=2; w[3]=-1;
        check("rich lanes=8 step=-1 primary=2 lane_m=-1".equals(
                kr.danpung.dnative.DLanesBridge.line(165,w,0,4)), "AA state detail");
        check(" epoch=4294967297 generation=9223372036854775807".equals(
                kr.danpung.dnative.DLanesBridge.line(216,w,4294967297L,Long.MAX_VALUE)), "64-bit route suffix");
    }

    private static void captureRows() throws Exception {
        Path root=Files.createTempDirectory("danpung-repeat-").toRealPath();
        String previous=DanpungLane.root, caller="roundtrip";
        Path app=root.resolve(DanpungLane.packageFor("aa")), dir=app.resolve("files");
        Path file=dir.resolve(DanpungLog.fileName());
        try {
            DanpungLane.root=root.toString()+File.separator;
            byte[] in=new byte[257], after=new byte[81];
            in[0]=after[0]=(byte)0xf1;
            android.util.Log.LINES.clear();
            for(int i=0; i<=200; ++i) {
                in[256]=(byte)i;
                DanpungLane.capture("aa",caller,6,in,after,null);
            }
            check(android.util.Log.LINES.size()==1,"bounded prefix deduplicated");
            check(read(file).contains("repeat=200 same-frame"),"two hundred receipts");
            in[255]=1;
            DanpungLane.capture("aa",caller,6,in,after,"");
            DanpungLane.capture("aa",caller,6,in,after,"");
            after[80]=1;
            DanpungLane.capture("aa",caller,6,in,after,"");
            DanpungLane.capture("aa",caller,6,in,null,"");
            DanpungLane.capture("aa",caller,6,in,null," gate=block");
            DanpungLane.capture("aa",caller,5,in,null," gate=block");
            DanpungLane.capture("aa",caller,5,java.util.Arrays.copyOf(in,256),null," gate=block");
            DanpungLane.capture("aa",caller,5,new byte[0],null," gate=block");
            DanpungLane.capture("aa",caller,5,null,null," gate=block");
            check(android.util.Log.LINES.size()==9 && read(file).contains("repeat=1 same-frame"),
                    "mutable in and out, null, length, mode and extra text are independent");
        } finally {
            DanpungLane.root=previous;
            android.util.Log.LINES.clear();
            for(Path p:new Path[]{file,dir,app,root}) Files.deleteIfExists(p);
        }
    }

    private static void records()throws Exception{
        Path path=Files.createTempFile("danpung-record-",".txt");
        try{
            for(int limit:new int[]{0,8,16,64,127,200,256,320,512,1024,2048,4096}){
                byte[] known=new byte[limit];
                for(int i=0;i<limit;i++)known[i]=(byte)i;
                Files.write(path,known);
                check(java.util.Arrays.equals(known,NativeFiles.recordBytes(path.toFile(),limit)),"exact size "+limit);
                Files.write(path,new byte[]{55},java.nio.file.StandardOpenOption.APPEND);
                if(limit>0)check(java.util.Arrays.equals(known,NativeFiles.prefix(path.toFile(),limit)),"prefix "+limit);
                try{
                    NativeFiles.recordBytes(path.toFile(),limit);
                    throw new AssertionError("accepted truncated record "+limit);
                }catch(java.io.IOException overflow){check(true,"oversize "+limit);}
            }
        }finally{Files.deleteIfExists(path);}
    }

    public static void main(String[] args) throws Exception {
        writerIds();
        records();
        diagnosticSnapshots();
        exercise(args.length != 0 && "denied".equals(args[0]));
        expiry();
        recentMetrics();
        navigationMetrics(false);
        SystemProperties.P.put("sys.danpung.recent", 1);
        DanpungLog.reset();
        navigationMetrics(true);
        SystemProperties.P.put("sys.danpung.accstop", 1);
        DanpungLog.reset();
        navigationMetrics(false);
        accessoryMetrics();
        SystemProperties.P.put("persist.danpung.log", 1);
        DanpungLog.reset();
        ownerPacketReads();
        laneLines();
        captureRows();
        System.out.println("HostLogFenceTest passed=" + checks);
    }
}
