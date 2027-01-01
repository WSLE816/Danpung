package kr.danpung.cpc;

import java.util.*;

/**
 * Exercise the service, read, registration, update and write views of one negotiated layout. The car's values come
 * from DCore (DCL1 words through DCoreCpMap.readings); the equipment mask and steps are DCore's caps_mask.
 */
final class CpClimateCatalogTest {
    private static final VsChannel.Log QUIET=new VsChannel.Log() { public void log(String text) {} };
    private static void check(boolean truth,String why) { if (!truth) throw new AssertionError(why); }
    private static Map<?,?> request(VehicleState state,String command,Object values) {
        byte[] wire=VehicleState.wrap(VehicleState.dict("command",command,"transactionID",1L,"values",values));
        Map<?,?> outer=(Map<?,?>)OpackCodec.decode(state.handle(0,wire).get(0).message);
        return (Map<?,?>)OpackCodec.decode((byte[])outer.get("pluginData"));
    }
    private static Set<Long> iids(VehicleState state) {
        Map<?,?> reply=(Map<?,?>)request(state,"configRequest",Collections.emptyList()).get("values");
        Set<Long> result=new HashSet<Long>();
        for (Object a:(List<?>)reply.get("accessories")) {
            for(Object s:(List<?>)((Map<?,?>)a).get("services")) {
                result.add((Long)((Map<?,?>)s).get("iid"));
                for(Object c:(List<?>)((Map<?,?>)s).get("characteristics"))
                    result.add((Long)((Map<?,?>)c).get("iid"));
            }
        }
        return result;
    }
    private static Map<Long,Object> map(Object... pairs) {
        Map<Long,Object> m=new LinkedHashMap<Long,Object>();
        for (int i=0;i<pairs.length;i+=2) m.put(((Number)pairs[i]).longValue(),pairs[i+1]);
        return m;
    }

    /** DCC4 status 0 words with nothing read (DCore's reply before any DATC/BCM value). */
    private static int[] words() {
        int[] w=new int[AaClimateMap.REPLY_WORDS];
        Arrays.fill(w,-1);
        w[0]=0; w[7]=1; w[AaClimateMap.OPERABLE]=0; w[AaClimateMap.AMBIENT_HALF_C]=AaClimateMap.AMBIENT_UNKNOWN;
        w[AaClimateMap.SEAT_CAPS]=0; w[AaClimateMap.STEER_MAX]=0;
        return w;
    }

    @SuppressWarnings("unchecked")
    private static Map<Long,Object> notification(List<VehicleState.Out> frames) {
        check(frames.size()==1 && frames.get(0).lane==VehicleState.HIGH,"exactly one high-priority update");
        Map<?,?> outer=(Map<?,?>)OpackCodec.decode(frames.get(0).message);
        Map<?,?> body=(Map<?,?>)OpackCodec.decode((byte[])outer.get("pluginData"));
        check("updateNotify".equals(body.get("command")),"update command");
        return (Map<Long,Object>)body.get("values");
    }

    private static void seatReports() throws Exception {
        java.io.File oldClimate=DanpungClimate.activeClimateFlag,oldTheme=DanpungClimate.activeThemeFlag;
        java.io.File flag=java.io.File.createTempFile("climate",".flag");
        String key="persist.danpung.cp.theme", climate=DanpungClimate.PROP_ON;
        String oldOn=android.os.SystemProperties.get(climate), oldEnabled=android.os.SystemProperties.get(key);
        try {
            DanpungClimate.activeClimateFlag=DanpungClimate.activeThemeFlag=flag;
            android.os.SystemProperties.set(climate,"1");
            android.os.SystemProperties.set(key,"1");
            final List<String> lines=new ArrayList<String>();
            VsChannel.Log log=new VsChannel.Log(){public void log(String text){lines.add(text);}};
            VehicleState state=new VehicleState(log,true,false,CpClimateCatalog.ALL);
            final List<Long> commands=new ArrayList<Long>();
            state.car=new VehicleState.Car(){
                public void phoneWrote(VehicleState session,Map<Long,Object> written,Map<Long,Object> now){
                    commands.addAll(written.keySet());
                }
            };
            VsChannel[] lanes=new VsChannel[2];
            lanes[0]=new VsChannel(0,flag,log,new VehicleState[]{state},lanes);
            lanes[1]=new VsChannel(1,flag,log,lanes[0].state,lanes);
            for(long[] pair : VehicleState.LEVELLED) {
                if(pair[0]==VehicleState.FAN_LEVEL) continue;
                long level=pair[0],on=pair[1];
                request(state,"registerRequest",Arrays.asList(level,on));
                for(long n : new long[]{3,2,1,0}) {
                    byte[] write=VehicleState.wrap(VehicleState.dict("command","writeRequest","transactionID",1L,
                            "values",VehicleState.dict(level,n)));
                    check(state.handle(0,write).size()==1,"acknowledge only until the car reports");
                    Map<Long,Object> measured=new LinkedHashMap<Long,Object>();
                    measured.put(level,n);measured.put(on,n>0);
                    Map<Long,Object> expected=level==1042L || level==1046L ? Collections.singletonMap(level,(Object)n) : measured;
                    check(notification(state.fromCar(measured)).equals(expected),"confirmed advertised seat values "+level);
                    check(state.fromCar(measured).isEmpty(),"stable report suppressed");
                }
            }
            check(commands.size()==24,"six independent actuator pairs");
            VehicleState restored=new VehicleState(log,true,false,CpClimateCatalog.ALL);
            request(restored,"registerRequest",Arrays.asList(1026L,1027L));
            restored.fromDcore(map(1026L,0L,1027L,false));
            // The level is still known, but a sample omitted the switch.
            // Publish the restored switch before the unchanged level and
            // never allow a truncated 64-bit value to consume a retry.
            check(restored.fromDcore(map(1026L,0L)).isEmpty(),"incomplete pair is silent");
            Map<Long,Object> complete=map(1027L,false,1026L,0L);
            check(new ArrayList<Long>(notification(restored.fromDcore(complete)).keySet())
                    .equals(Arrays.asList(1027L,1026L)),"changed switch before repeated level");
            restored.retrySeatReports(1);
            check(restored.fromCar(map(1026L,1L<<32,1027L,false)).isEmpty(),"no narrowing on seat level");
            check(restored.fromCar(map((1L<<32)+1026L,0L,1027L,false)).isEmpty(),"no narrowing on seat id");
            check(notification(restored.fromCar(complete)).equals(complete),"retry still pending");
            check(restored.fromCar(complete).isEmpty(),"retry consumed once");
            java.nio.file.Path directory=java.nio.file.Files.createTempDirectory("seat-snapshot");
            try {
                state.sessionGen=71;
                state.seatSnapshot=SeatSnapshot.begin(directory.toFile(),state);
                request(state,"registerRequest",Arrays.asList(1042L,1043L));
                byte[] high=VehicleState.wrap(VehicleState.dict("command","registerRequest","transactionID",1L,
                        "values",Arrays.asList(1042L,1046L,571L)));
                state.handle(1,high);
                // DCore가 보고한 앞좌석(열선 0, 통풍 0 → 3) 값. 레거시 원시값(raw)은 더 이상 없다.
                Map<Long,Object> measured=map(1026L,0L,1027L,false,1042L,0L,1043L,false);
                request(state,"writeRequest",VehicleState.dict(1042L,3L));
                check(state.fromCar(measured).isEmpty(),"pre-actuation OFF must not consume pending fan report");
                measured=map(1026L,0L,1027L,false,1042L,3L,1043L,true);
                List<VehicleState.Out> update=state.fromCar(measured);
                check(Long.valueOf(3).equals(notification(update).get(1042L)),"first confirmed high");
                lanes[0].deliver(state,update);
                checkSavedState(directory,state);
            } finally {
                for (java.io.File item: directory.toFile().listFiles()) java.nio.file.Files.delete(item.toPath());
                java.nio.file.Files.delete(directory);
            }
            VehicleState one=new VehicleState(log,true,false,1<<20);
            request(one,"registerRequest",Arrays.asList(1042L,1046L));
            Map<Long,Object> sample=new LinkedHashMap<Long,Object>();sample.put(1042L,2L);sample.put(1043L,true);
            List<VehicleState.Out> frames=one.fromCar(sample);
            check(notification(frames).equals(Collections.singletonMap(1042L,2L)),"only subscribed fan level");
            lanes[0].deliver(one,frames);
            check(lines.contains("VS notify lane=-1 ok=0 1042=2"),"actual failed transmission");
            check(notification(one.fromCar(sample)).size()==1,"resend current sensor reading on delivery failure");
            java.lang.reflect.Field writer=VsChannel.class.getDeclaredField("writer");
            writer.setAccessible(true);
            java.io.ByteArrayOutputStream sink=new java.io.ByteArrayOutputStream();
            java.net.Socket socket=new java.net.Socket();
            lanes[0].current=socket;
            CpStreamBridgeFixture.install();
            try {
                check(kr.danpung.dnative.DCarPlayBridge.streamCipherInit(0,new byte[64]) >= 0, "test slot");
                writer.set(lanes[0],new VsChannel.Writer(socket,sink,0,one));
                lanes[0].deliver(one,frames);
                check(lines.contains("VS notify lane=0 ok=1 1042=2") && sink.size()>0,"successful encrypted fallback");
                int bytes=sink.size();
                lanes[0].deliver(state,frames);
                check(sink.size()==bytes,"no stale generation notification");
            } finally {
                CpStreamBridgeFixture.uninstall();
            }
            socket.close();
        } finally {
            DanpungClimate.activeClimateFlag=oldClimate;DanpungClimate.activeThemeFlag=oldTheme;
            android.os.SystemProperties.set(climate,oldOn);android.os.SystemProperties.set(key,oldEnabled);
            java.nio.file.Files.delete(flag.toPath());
        }
    }

    private static void checkSavedState(java.nio.file.Path directory,VehicleState state) throws Exception {
        java.nio.file.Path current=directory.resolve(SeatSnapshot.FILE);
        if (!directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            check(!java.nio.file.Files.exists(current),"no publication when 0600 cannot be set");
            return;
        }
        String data=new String(java.nio.file.Files.readAllBytes(current),"US-ASCII");
        check(data.contains("gen=71\n") && data.contains("sub0=256\n") && data.contains("sub1=5376\n")
                && data.contains("write=1042,3,1\n") && data.contains("tx=-1,0,1\n")
                && data.contains("max=3,3,3,3,3,3,2\n") && data.contains("raw=-1,-1,-1,-1,-1\n")
                && data.contains("level=-1,-1,-1,-1,-1,-1,-1\n"),"numeric seat snapshot (DCore owns raw readings) "+data);
        for(String line:data.split("\n")) check(line.matches("[a-z0-9]+=[0-9,-]+"),"numeric allowlist");
        check("rw-------".equals(java.nio.file.attribute.PosixFilePermissions.toString(
                    java.nio.file.Files.getPosixFilePermissions(current))),"private seat mode");
        state.sessionGen=72;
        SeatSnapshot next=SeatSnapshot.begin(directory.toFile(),state);
        int[] receipt = new int[52];
        Map<Object,Object> sent = new java.util.LinkedHashMap<Object,Object>();
        sent.put(1042L, 3L); sent.put(571L, Boolean.TRUE); sent.put(1034L, 0x100000001L);
        check("1042=3 571=true 1034=4294967297".equals(SeatSnapshot.report(sent,receipt))
                && receipt[8]==3 && receipt[12]==1 && receipt[4]==-1 && receipt[13]==20,
                "numeric seat report retains order without truncation");
        state.seatSnapshot.delivery(0,java.util.Arrays.copyOf(receipt,13));
        check(data.equals(new String(java.nio.file.Files.readAllBytes(directory.resolve(SeatSnapshot.FILE+".prev")),"US-ASCII"))
                && new String(java.nio.file.Files.readAllBytes(current),"US-ASCII").contains("gen=72\n"),
                "stale session cannot replace current or previous");
        java.nio.file.Path temp=directory.resolve(SeatSnapshot.FILE+".tmp");
        java.nio.file.Path target=directory.resolve("foreign");
        java.nio.file.Files.write(target,new byte[]{7});
        java.nio.file.Files.createSymbolicLink(temp,target);
        next.write(1042L,2L);
        check(Arrays.equals(new byte[]{7},java.nio.file.Files.readAllBytes(target))
                && java.nio.file.Files.isSymbolicLink(temp),"temporary symlink refused");
        java.nio.file.Files.delete(temp);
        java.nio.file.Files.delete(target);
        java.nio.file.Files.delete(current);
        java.nio.file.Files.createSymbolicLink(current,target);
        next.write(1042L,1L);
        check(java.nio.file.Files.isSymbolicLink(current) && !java.nio.file.Files.exists(target),"dangling final symlink refused");
        java.nio.file.Path foreign=java.nio.file.Files.createDirectory(directory.resolve("foreign-dir"));
        java.nio.file.Path link=java.nio.file.Files.createSymbolicLink(directory.resolve("files"),foreign);
        SeatSnapshot.begin(link.toFile(),state);
        check(foreign.toFile().list().length==0,"never follow a linked app files directory");
        java.nio.file.Files.delete(link);
        java.nio.file.Files.delete(foreign);
    }

    private static void cabinOff() {
        List<Long> power = Arrays.asList(519L, 564L, 533L, 567L);
        List<Long> targets = Arrays.asList(520L, 534L);
        // DCore: HVAC 상태 확인(OPERABLE bit 28) + OFF(bit 29 없음), Driver Only 0, 송풍 미판독.
        int[] offWords = words();
        offWords[AaClimateMap.DRIVER_ONLY] = 0;
        offWords[AaClimateMap.OPERABLE] = DCoreCpMap.HVAC_KNOWN_BIT;
        Map<Long,Object> sample = DCoreCpMap.readings(offWords, CpClimateCatalog.ALL);
        check(sample.equals(map(514L,false,519L,false,564L,false,533L,false,567L,false)), "DCL1 OFF readings "+sample);
        for (int[] syncCase : new int[][] {{0}, {-1}}) {
            offWords[AaClimateMap.SYNC] = syncCase[0];
            sample = DCoreCpMap.readings(offWords, CpClimateCatalog.ALL);
            VehicleState state = new VehicleState(QUIET,true,false,CpClimateCatalog.ALL);
            request(state,"registerRequest",power);
            Map<?,?> before=(Map<?,?>)request(state,"readRequest",targets).get("values");
            Map<Long,Object> notified=notification(state.fromCar(sample));
            for (long iid : power) check(Boolean.FALSE.equals(notified.get(iid)), "first OFF notifies "+iid);
            check(before.equals(request(state,"readRequest",targets).get("values")), "OFF retains both targets");
            state = new VehicleState(QUIET,true,false,CpClimateCatalog.ALL);
            state.fromCar(sample);
            for (Object value : ((Map<?,?>)request(state,"registerRequest",power).get("values")).values())
                check(Boolean.FALSE.equals(value), "late subscriber sees OFF");
            int[] on = words();
            on[1] = 46; on[8] = 42; on[AaClimateMap.SYNC] = 0; on[AaClimateMap.DRIVER_ONLY] = 0;
            on[AaClimateMap.OPERABLE] = DCoreCpMap.HVAC_KNOWN_BIT | DCoreCpMap.HVAC_ON_BIT;
            state.fromCar(DCoreCpMap.readings(on, CpClimateCatalog.ALL));
            Map<?,?> now=(Map<?,?>)request(state,"readRequest",targets).get("values");
            check(Double.valueOf(23).equals(now.get(520L)) && Double.valueOf(21).equals(now.get(534L)),
                    "targets restored from vehicle");
            on[AaClimateMap.DRIVER_ONLY] = 1;
            check(Boolean.FALSE.equals(DCoreCpMap.readings(on, CpClimateCatalog.ALL).get(533L)), "driver only");
        }
        // 전원 미판독(OPERABLE 상위 비트 없음·송풍 미판독): 전원 특성을 추정하지 않는다.
        int[] unknownPower = words();
        unknownPower[AaClimateMap.SYNC] = 0; unknownPower[AaClimateMap.DRIVER_ONLY] = 0;
        for (int operable : new int[] {0, -1, 1 << AaClimateMap.SYNC_TOGGLE}) {
            unknownPower[AaClimateMap.OPERABLE] = operable;
            Map<Long,Object> unknownSample=DCoreCpMap.readings(unknownPower, CpClimateCatalog.ALL);
            for(long iid:power) check(!unknownSample.containsKey(iid),"unknown power "+iid);
        }
        // 싱글존(조수석 장비 없음): DCore caps_mask에서 비트 4·6이 빠지면 조수석 특성은 선언·구독·판독되지 않는다.
        VehicleState single=new VehicleState(QUIET,true,false,CpClimateCatalog.ALL & ~(1<<4 | 1<<6));
        single.fromCar(DCoreCpMap.readings(offWords, CpClimateCatalog.ALL & ~(1<<4 | 1<<6)));
        for(String op:Arrays.asList("registerRequest","readRequest"))
            check(((Map<?,?>)request(single,op,Arrays.asList(533L,534L,567L)).get("errors")).size()==3,
                    "single zone "+op);
    }

    private static void staleOffAfterWrite() throws Exception {
        java.io.File oldClimate=DanpungClimate.activeClimateFlag, oldTheme=DanpungClimate.activeThemeFlag;
        java.io.File flag=java.io.File.createTempFile("cabin", ".flag");
        String climate=DanpungClimate.PROP_ON, theme="persist.danpung.cp.theme";
        String oldOn=android.os.SystemProperties.get(climate), oldThemeOn=android.os.SystemProperties.get(theme);
        try {
            DanpungClimate.activeClimateFlag=DanpungClimate.activeThemeFlag=flag;
            android.os.SystemProperties.set(climate,"1");
            android.os.SystemProperties.set(theme,"1");
            VehicleState s=new VehicleState(QUIET,true,false,CpClimateCatalog.ALL);
            final List<Long> writes=new ArrayList<Long>();
            s.car=new VehicleState.Car() {
                public void phoneWrote(VehicleState state,Map<Long,Object> requested,Map<Long,Object> values) {
                    writes.addAll(requested.keySet());
                }
            };
            Map<Long,Object> stale=map(514L,false,519L,false,564L,false,533L,false,567L,false);
            s.fromCar(stale);
            request(s,"writeRequest",VehicleState.dict(533L,true));
            check(writes.equals(Arrays.asList(533L)), "only phone command goes to DATC");
            s.fromCar(stale);
            Map<?,?> read=(Map<?,?>)request(s,"readRequest",Arrays.asList(519L,533L)).get("values");
            check(Boolean.TRUE.equals(read.get(533L)) && Boolean.FALSE.equals(read.get(519L)),
                    "pending passenger ON survives an older OFF reading");
            check(writes.size()==1,"poll never sends a power command");
        } finally {
            DanpungClimate.activeClimateFlag=oldClimate; DanpungClimate.activeThemeFlag=oldTheme;
            android.os.SystemProperties.set(climate,oldOn); android.os.SystemProperties.set(theme,oldThemeOn);
            java.nio.file.Files.deleteIfExists(flag.toPath());
        }
    }

    /** ClimateMap.commands의 533/567 파생 송풍 가드(DCoreCpMap.goals가 그대로 쓴다). */
    private static void derivedFanGuard() {
        Map<Long, Object> writePassOn = Collections.<Long, Object>singletonMap(ClimateMap.PASSENGER_ON, Boolean.TRUE);
        Map<Long, Object> nowOff = map(ClimateMap.HVAC_ON, false, ClimateMap.DRIVER_ZONE_ON, false, ClimateMap.FAN_LEVEL, 0L);
        List<ClimateMap.Command> cNull = ClimateMap.commands(writePassOn, Collections.<Long, Object>emptyMap(), 1, false, 127, true);
        check(cNull.size() == 1 && cNull.get(0).kind == ClimateMap.FRONT && cNull.get(0).a == ClimateMap.FRONT_DRIVER_ONLY,
                "missing HVAC_ON never synthesizes companion fan()");
        List<ClimateMap.Command> cUndet = ClimateMap.commands(writePassOn, nowOff, 1, false, 127, false);
        check(cUndet.size() == 1 && cUndet.get(0).kind == ClimateMap.FRONT,
                "undetected Driver Only never synthesizes companion fan()");
        List<ClimateMap.Command> cDet = ClimateMap.commands(writePassOn, nowOff, 1, false, 127, true);
        check(cDet.size() == 2 && cDet.get(0).kind == ClimateMap.VR && cDet.get(0).a == 5
                && cDet.get(1).kind == ClimateMap.FRONT && cDet.get(1).a == ClimateMap.FRONT_DRIVER_ONLY && cDet.get(1).b == 0,
                "detected Driver Only + confirmed HVAC_ON=false synthesizes [fan(1), front(24,0)]");
    }

    /** 단위 미상(-1): 온도 쓰기는 만들지 않고 온도 외 조작은 유지한다(DCore로 가는 목표도 같다). */
    private static void unknownUnit() {
        List<ClimateMap.Command> tempBlocked = ClimateMap.commands(
                Collections.<Long,Object>singletonMap(ClimateMap.DRIVER_TARGET, 21.0), Collections.<Long,Object>emptyMap(),
                -1, false, 127, true);
        List<ClimateMap.Command> acAllowed = ClimateMap.commands(
                Collections.<Long,Object>singletonMap(ClimateMap.COMPRESSOR, Boolean.TRUE), Collections.<Long,Object>emptyMap(),
                -1, false, 127, true);
        check(tempBlocked.isEmpty() && acAllowed.size() == 1, "unknown unit withholds temp writes, keeps A/C");
    }

    /** Exercise actual OPACK admission, the queued batch, and the final DCL1 comparison. */
    private static final class PowerWire extends DCoreClimateClient.Wire {
        final int[] words;
        final List<String> seen = new ArrayList<String>();
        byte[] response;
        PowerWire(int[] values) { words = values.clone(); }
        @Override int send(int fd, byte[] frame, int timeout) {
            java.nio.ByteBuffer req = java.nio.ByteBuffer.wrap(frame).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int op = req.get(12) & 255, expected = req.getInt(13);
            seen.add(op + ":" + expected);
            if (op == AaClimateMap.SET_FAN) {
                words[2] = expected & 255;
                if (words[2] == 0) words[17] &= ~DCoreCpMap.HVAC_ON_BIT;
                else words[17] |= DCoreCpMap.HVAC_ON_BIT | (1 << AaClimateMap.DRIVER_ONLY_TOGGLE);
            }
            java.nio.ByteBuffer reply = java.nio.ByteBuffer.allocate(16 + words.length * 4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            reply.put(new byte[] {'D','C','L','1',2,0x11}).putShort((short)(reply.capacity() - 8));
            reply.putInt(req.getInt(8)).putInt(0).putInt(1);
            for (int i = 1; i < words.length; i++) reply.putInt(words[i]);
            response = reply.array();
            return frame.length;
        }
        @Override int recv(int fd, byte[] dst, int timeout) {
            System.arraycopy(response, 0, dst, 0, response.length);
            return response.length;
        }
    }

    private static void snapshot(DCoreClimateClient client, Object connection, int[] words, int caps) throws Exception {
        java.lang.reflect.Field f = DCoreClimateClient.class.getDeclaredField("latest");
        f.setAccessible(true);
        java.lang.reflect.Constructor<?> ctor = f.getType().getDeclaredConstructor(
                Object.class, int.class, int[].class);
        ctor.setAccessible(true);
        f.set(client, ctor.newInstance(connection, caps, words.clone()));
    }

    private static void exchange(int[] words, int[] refresh, Map<Long,Object> written, long result,
                                 String... expected) throws Exception {
        PowerWire wire = new PowerWire(words);
        VehicleState vs = new VehicleState(QUIET, true, false, CpClimateCatalog.ALL);
        DCoreClimateClient client = new DCoreClimateClient(new VehicleState[]{vs}, wire);
        vs.car = client;
        Object connection = new Object();
        snapshot(client, connection, words, CpClimateCatalog.ALL);
        client.seed(vs);
        Map<?,?> errors = (Map<?,?>)request(vs, "writeRequest", written).get("errors");
        for (Long iid : written.keySet())
            check(Long.valueOf(result).equals(errors.get(iid)), "response " + written + " " + errors);
        java.lang.reflect.Field q = DCoreClimateClient.class.getDeclaredField("writes");
        q.setAccessible(true);
        Queue<?> queue = (Queue<?>)q.get(client);
        if (refresh != null) snapshot(client, connection, refresh, CpClimateCatalog.ALL);
        if (!queue.isEmpty()) {
            Object batch = queue.remove();
            java.lang.reflect.Method send = DCoreClimateClient.class.getDeclaredMethod(
                    "execute", int.class, Object.class, batch.getClass());
            send.setAccessible(true);
            send.invoke(client, 4, connection, batch);
        }
        check(queue.isEmpty() && wire.seen.equals(Arrays.asList(expected)), "DCL1 " + written + " " + wire.seen);
    }

    private static void powerWrites() throws Exception {
        java.io.File flag = java.io.File.createTempFile("cp-zone", ".on");
        java.io.File oldFlag = DanpungClimate.activeClimateFlag;
        String oldOn = android.os.SystemProperties.get(DanpungClimate.PROP_ON), oldRail = DanpungClimate.rail;
        try {
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, "1");
            DanpungClimate.activeClimateFlag = flag;
            DanpungClimate.rail = ClimateAuthority.DCORE;
            int[] off = words();
            off[2] = off[15] = 0;
            off[17] = DCoreCpMap.HVAC_KNOWN_BIT | (1 << 17) | (1 << 19);
            int[] on = off.clone();
            on[2] = 3;
            on[17] |= DCoreCpMap.HVAC_ON_BIT;
            int[] single = off.clone();
            single[15] = -1;
            single[17] &= ~(1 << 17);
            int[] only = off.clone();
            only[15] = 1;
            only[17] &= ~(1 << 17);
            int[] unknown = off.clone();
            unknown[17] &= ~DCoreCpMap.HVAC_KNOWN_BIT;
            check(!DCoreCpMap.readings(single, CpClimateCatalog.ALL).containsKey(533L), "no passenger on single-zone OFF");
            for (long iid : new long[]{519L, 564L, 533L, 567L}) {
                exchange(off, null, map(iid, true), 0, "22:1");
                exchange(on, null, map(iid, true), 0);
                exchange(unknown, null, map(iid, true), VehicleState.NO_VALUE);
                exchange(off, unknown, map(iid, true), 0);
                exchange(off, on, map(iid, true), 0);
            }
            for (long iid : new long[]{533L, 567L}) {
                exchange(single, null, map(iid, true), VehicleState.NO_VALUE);
                exchange(off, single, map(iid, true), 0);
                exchange(off, only, map(iid, true), 0);
                exchange(only, null, map(iid, true), 0, "17:1");
                exchange(on, null, map(iid, false), 0, "17:0");
                exchange(off, null, map(iid, false), 0);
            }
            exchange(on, null, map(519L, false), 0, "22:768");
            exchange(off, null, map(519L, true, 564L, true, 533L, true, 567L, true), 0, "22:1");
            exchange(on, null, map(519L, false, 564L, true, 567L, true), 0, "22:768");
            exchange(on, null, map(533L, true, 564L, true, 519L, false), 0, "22:768");
            exchange(off, null, map(533L, true, 567L, false), 0);
            exchange(only, null, map(533L, true, 525L, 4L, 519L, true), 0, "22:4", "17:1");
            exchange(off, null, map(567L, true, 525L, 0L), 0);
            exchange(off, null, map(519L, 1L), VehicleState.NO_VALUE);
            int[] missing = off.clone();
            missing[1] = 46;
            exchange(missing, null, map(534L, 22.0), VehicleState.NO_VALUE);
            exchange(missing, null, map(538L, true), VehicleState.NO_VALUE);
            missing[2] = -1;
            exchange(missing, null, map(567L, true), VehicleState.NO_VALUE);
            missing[2] = 0;
            missing[7] = 0;
            exchange(missing, null, map(533L, true), VehicleState.NO_VALUE);
        } finally {
            DanpungClimate.activeClimateFlag = oldFlag;
            DanpungClimate.rail = oldRail;
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, oldOn);
            java.nio.file.Files.deleteIfExists(flag.toPath());
        }
    }

    static void temperatureRanges() {
        int[] hvacVersions={63250,42418,18513,65265};
        double[] min={16,16.5,17,17},max={32.5,27.5,32,27};
        for (int range=0; range<=3; range++) {
            int packed=0x1fffffff | (range<<29);
            check(VehicleState.accessoryVersionCode(512,packed)==hvacVersions[range],"native HVAC version");
            check(VehicleState.accessoryVersionCode(1024,packed)==21592,"seat version unaffected");
            VehicleState state=new VehicleState(QUIET,false,false,CpClimateCatalog.ALL,packed>>>22);
            Map<?,?> reply=(Map<?,?>)request(state,"configRequest",Collections.emptyList()).get("values");
            Set<Long> seen=new HashSet<Long>();
            for(Object a:(List<?>)reply.get("accessories")) {
                for(Object s:(List<?>)((Map<?,?>)a).get("services")) {
                    for(Object c:(List<?>)((Map<?,?>)s).get("characteristics")) {
                        Map<?,?> ch=(Map<?,?>)c;
                        long iid=(Long)ch.get("iid");
                        if (iid!=520 && iid!=534) continue;
                        seen.add(iid);
                        check(Double.valueOf(min[range]).equals(ch.get("minimumValue")),"minimum "+iid);
                        check(Double.valueOf(max[range]).equals(ch.get("maximumValue")),"maximum "+iid);
                    }
                }
            }
            check(seen.size()==2,"both temperature controls");
        }
        int[] w=words();
        w[1]=w[8]=44;
        for (long iid:new long[] {520,534}) {
            w[AaClimateMap.OPERABLE]=2<<20;
            check(DCoreCpMap.canWrite(w,CpClimateCatalog.ALL,iid,30.0),"old numeric range");
            w[AaClimateMap.OPERABLE]=(1<<30)|(1<<20);
            check(!DCoreCpMap.canWrite(w,CpClimateCatalog.ALL,iid,30.0),"new avoids silently writing HI");
            check(DCoreCpMap.canWrite(w,CpClimateCatalog.ALL,iid,27.5),"new HI");
            check(!DCoreCpMap.canWrite(w,CpClimateCatalog.ALL,iid,22.25),"invalid half step");
            w[AaClimateMap.OPERABLE]=5<<20;
            check(!DCoreCpMap.canWrite(w,CpClimateCatalog.ALL,iid,27.5),"unresolved disallows HI");
            w[AaClimateMap.OPERABLE]=3<<20;
            check(!DCoreCpMap.canWrite(w,CpClimateCatalog.ALL,iid,22.0),"heaterless");
        }
    }

    private static void smartPresentation() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("cp-smart-layout-");
        java.io.File flag = dir.resolve("cpclimate.on").toFile();
        java.nio.file.Path layout = dir.resolve("cpcc.layout");
        DCoreClimateClient saved = DanpungClimate.dcore;
        DCoreClimateClient client = new DCoreClimateClient(new VehicleState[1]);
        Object connection = new Object();
        int[] state = words();
        int caps = CpClimateCatalog.ALL | (37 << 22);
        int packed = caps | (2 << 29);
        try {
            DanpungClimate.dcore = client;
            java.nio.file.Files.write(layout, ("v2:" + ((7 << 22) | 8) + "\n").getBytes("US-ASCII"));
            for (int choice = 0; choice < 8; choice++) {
                state[AaClimateMap.OPERABLE] = (2 << 20) | (1 << 26) | (choice << 23);
                snapshot(client, connection, state, caps);
                int selected = CarPlayPolicy.selectedCaps(flag, packed);
                check((selected >>> 22) == (packed >>> 22), "DCP2 temperature and step bits");
                check(client.presentationFlags(caps) == 0, "reject stale caps/profile pair");
                VehicleState vs = new VehicleState(QUIET, false, false, selected & CpClimateCatalog.ALL,
                        selected >>> 22);
                state[AaClimateMap.OPERABLE] ^= 7 << 23;
                snapshot(client, connection, state, caps);
                Set<Long> ids = iids(vs);
                check(ids.contains(1026L) == ((choice & 1) == 0) && ids.contains(1042L) == ((choice & 1) != 0),
                        "driver first signal frozen");
                check(ids.contains(1030L) == ((choice & 2) == 0) && ids.contains(1046L) == ((choice & 2) != 0),
                        "passenger first signal frozen");
                check(ids.contains(571L) == ((choice & 4) == 0) && ids.contains(516L) == ((choice & 4) != 0),
                        "wheel first signal frozen");
                check(CarPlayPolicy.selectedCaps(flag, packed) != selected, "new session reads new snapshot");
            }
            client.detachService();
            check(client.presentationFlags(packed) == 0, "no preference survives service detach");
        } finally {
            DanpungClimate.dcore = saved;
            java.nio.file.Files.deleteIfExists(layout);
            java.nio.file.Files.deleteIfExists(dir);
        }
    }

    static void run() throws Exception {
        smartPresentation();
        temperatureRanges();
        powerWrites();
        cabinOff();
        staleOffAfterWrite();
        seatReports();
        VehicleState all=new VehicleState(QUIET,true,false,CpClimateCatalog.ALL);
        List<Long> withdrawn=Arrays.asList(1043L,1047L);
        check(!iids(all).contains(1043L) && !iids(all).contains(1047L),"front fans use measured level only");
        for(String command:Arrays.asList("readRequest","registerRequest"))
            check(((Map<?,?>)request(all,command,withdrawn).get("errors")).size()==2,"no stale on "+command);
        Map<?,?> rejected=(Map<?,?>)request(all,"writeRequest",VehicleState.dict(1043L,true,1047L,false)).get("errors");
        check(Long.valueOf(VehicleState.NO_VALUE).equals(rejected.get(1043L)) &&
                Long.valueOf(VehicleState.NO_VALUE).equals(rejected.get(1047L)),"stale on writes rejected");
        long[] c={515,516,517,520,534,564,567,525,528,530,538,541,545,549,559,1026,1030,
                571,1034,1038,1042,1046};
        for(int bit=0;bit<c.length;bit++) {
            VehicleState s=new VehicleState(QUIET,false,false,1<<bit);
            Set<Long> declared=iids(s);
            for(int i=0;i<c.length;i++) check(declared.contains(c[i])==(i==bit),"selection "+bit+"/"+i);
            check(declared.contains(770L),"unrelated style");
        }
        VehicleState compact=new VehicleState(QUIET,false,false,CpClimateCatalog.ALL & ~96);
        check(iids(compact).contains(520L) && !iids(compact).contains(564L),"zone power independent of target");
        List<Long> keys=Arrays.asList(564L,567L);
        check(((Map<?,?>)request(compact,"registerRequest",keys).get("errors")).size()==2,"hidden register");
        check(!compact.followed.contains(564L),"hidden subscriptions");
        check(compact.fromCar(Collections.singletonMap(564L,(Object)true)).isEmpty(),"hidden notification");
        check(((Map<?,?>)request(compact,"readRequest",keys).get("errors")).size()==2,"hidden read");
        check(VehicleState.NO_VALUE==((Long)((Map<?,?>)request(compact,"writeRequest",
                VehicleState.dict(564L,true)).get("errors")).get(564L)).longValue(),"hidden write");
        VehicleState theme=new VehicleState(QUIET,false,true,0);
        check(iids(theme).contains(770L)&&!iids(theme).contains(515L),"theme isolation");
        // 장비 마스크와 단계 수는 DCore(d_climate)가 판정한다. 여기서는 게시·필터·단계 상한·명령 변환만 본다.
        check(CpClimateCatalog.EQUIPMENT == 4166736 && (CpClimateCatalog.EQUIPMENT | CpClimateCatalog.BASE) == CpClimateCatalog.ALL
                && (CpClimateCatalog.EQUIPMENT & CpClimateCatalog.BASE) == 0, "EQUIPMENT + BASE partition ALL");
        for(int max=1;max<=2;max++) {
            int steps=max==2 ? 1<<2 : 0;
            check(CpClimateCatalog.levelMaximum(steps,571)==max,"wheel range");
            int[] w=words(); w[AaClimateMap.STEER_MAX]=max; w[AaClimateMap.STEER_HEAT]=max;
            check(Long.valueOf(max).equals(DCoreCpMap.readings(w,steps<<22).get(571L)),"wheel read");
            for(int n=0;n<=max;n++) {
                List<ClimateMap.Command> cmd=ClimateMap.commands(Collections.singletonMap(571L,(Object)(long)n),
                        Collections.<Long,Object>emptyMap(),1,false,steps,true);
                check(cmd.size()==1 && cmd.get(0).kind==ClimateMap.STEER && cmd.get(0).a==n,"wheel write");
            }
            VehicleState one=new VehicleState(QUIET,false,false,1<<17,steps);
            Object err=((Map<?,?>)request(one,"writeRequest",VehicleState.dict(571L,(long)max+1)).get("errors")).get(571L);
            check(Long.valueOf(VehicleState.NO_VALUE).equals(err),"wheel upper bound");
        }
        int[] w=words(); w[AaClimateMap.STEER_MAX]=0; w[AaClimateMap.STEER_HEAT]=0;
        check(!DCoreCpMap.readings(w,0).containsKey(571L),"no wheel without STEER_MAX");
        // 단계: 운전석 통풍 2단(1042), 조수석 통풍 3단(1046), 뒷좌석 왼쪽 열선 3단(1034) = steps 72.
        int steps=72;
        check(CpClimateCatalog.levelMaximum(steps,1042)==2 && CpClimateCatalog.levelMaximum(steps,1046)==3
                && CpClimateCatalog.levelMaximum(steps,1034)==3 && CpClimateCatalog.levelMaximum(steps,1038)==2
                && CpClimateCatalog.levelMaximum(steps,1026)==2 && CpClimateCatalog.levelMaximum(steps,520)==-1,
                "levelMaximum per actuator");
        w=words();
        w[3]=0; w[4]=0; w[5]=2; w[6]=-1; w[AaClimateMap.DRIVER_VENT]=2; w[AaClimateMap.PASSENGER_VENT]=3;
        Map<Long,Object> values=DCoreCpMap.readings(w,steps<<22);
        check(Long.valueOf(2).equals(values.get(1042L)) && Long.valueOf(3).equals(values.get(1046L))
                && Long.valueOf(2).equals(values.get(1034L)) && !values.containsKey(1038L),"vent and rear read");
        Map<Long,Object> write=new LinkedHashMap<Long,Object>();
        write.put(1042L,2L);write.put(1043L,true);write.put(1027L,false);
        List<ClimateMap.Command> cmds=ClimateMap.commands(write,values,1,false,steps,true);
        check(cmds.size()==1 && cmds.get(0).b==5,"paired vent level/ON and simultaneous heat OFF");
        write.clear();write.put(1034L,2L);
        cmds=ClimateMap.commands(write,values,1,false,steps,true);
        check(cmds.size()==1 && cmds.get(0).a==ClimateMap.SET_REAR_LEFT_SEAT && cmds.get(0).b==7,"rear command");
        derivedFanGuard();
        unknownUnit();
    }
}
