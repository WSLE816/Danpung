// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/** V039 StartSession 송신자와 독립된 TLV 수신자. 실제 소켓은 루프백만 사용한다. */
public final class AttachHistory {
    static final String LOOP = "127.0.0.1";
    static final String SSID = "Fixture_AP";
    static final String KEY = "Fixture42Key";
    static void check(boolean yes) { if (!yes) throw new AssertionError(); }
    static Map<Integer,byte[]> fields(ByteBuffer b) {
        Map<Integer,byte[]> result = new HashMap<Integer,byte[]>();
        while (b.hasRemaining()) {
            check(b.remaining()>=4);
            int n=(b.getShort() & 65535)-4, id=b.getShort() & 65535;
            check(n>=0 && n<=b.remaining());
            byte[] data=new byte[n]; b.get(data);
            check(result.put(id,data)==null);
        }
        return result;
    }
    static String strings(byte[] b) {
        check(b.length>1 && b[b.length-1]==0);
        return new String(b,0,b.length-1,StandardCharsets.UTF_8);
    }
    static final class Radio {
        final String ssid,key,address; final int channel;
        Radio(String s,String k,String a,int c) {ssid=s;key=k;address=a;channel=c;}
        boolean accepts(byte[] frame,int port) {
            if (frame==null) return false;
            ByteBuffer b=ByteBuffer.wrap(frame);
            check(b.getShort()==0x4040 && (b.getShort()&65535)==frame.length && b.getShort()==0x4301);
            Map<Integer,byte[]> f=fields(b),w=fields(ByteBuffer.wrap(f.get(1)));
            if (f.size()!=7 || f.get(2).length!=4 || ByteBuffer.wrap(f.get(2)).getInt()!=port) return false;
            byte[] ch=w.get(2);
            return ssid.equals(strings(w.get(0))) && key.equals(strings(w.get(1)))
                && (channel<0 ? ch==null : ch!=null && ch.length==1 && (ch[0]&255)==channel)
                && address.equals(strings(w.get(3)));
        }
    }
    static final class Fixture implements AutoCloseable {
        File dir,reply; DanpungTheme.Worker w;
        BootstrapGuardTestRunner.FakeWifiConfigV039 config=new BootstrapGuardTestRunner.FakeWifiConfigV039();
        Fixture(File root) throws Exception {
            dir=new File(root,"files");check(dir.mkdir());
            config.ConnectivitySSID=SSID;config.ConnectivityPSK=KEY;config.channel=149;
            BootstrapGuardTestRunner.FakeWifiManager wifi=new BootstrapGuardTestRunner.FakeWifiManager();
            wifi.config=config;
            StartSession.testBuiltInAddresses=Collections.singletonList(LOOP);
            w=BootstrapGuardTestRunner.makeWorker(dir,new File(root,"cptheme.on"),new File(root,"cpclimate.on"),wifi,
                    new ArrayList<String>(),new ArrayList<String>());
            reply=new File(dir,DanpungTheme.REPLY);
        }
        byte[] refresh(long now) throws Exception {
            CpLayoutDiag.testNow=now;android.os.SystemClock.nowMs=now;w.refresh();
            return reply.isFile()?Files.readAllBytes(reply.toPath()):null;
        }
        public void close() {
            w.close(); StartSession.testBuiltInAddresses=null;StartSession.testExternalLease=null;
            StartSession.testExternalOwned=false;
        }
    }
    static ServerSocket local(int port) throws IOException {
        ServerSocket s=new ServerSocket();
        try {
            s.setReuseAddress(true); s.bind(new InetSocketAddress(InetAddress.getByName(LOOP),port));
            s.setSoTimeout(1500);return s;
        } catch(IOException ex){s.close();throw ex;}
    }
    static void exchange(Radio radio, byte[] frame, ServerSocket receiver) throws Exception {
        check(radio.accepts(frame,receiver.getLocalPort()));
        // A private radio address is mapped only after credential/channel/route checks.
        // No system interfaces are reconfigured. No sockets are opened off loopback.
        try(Socket phone=new Socket()){
            phone.connect(new InetSocketAddress(LOOP,ByteBuffer.wrap(fields((ByteBuffer)ByteBuffer.wrap(frame)
                    .position(6)).get(2)).getInt()),1500);
            phone.setSoTimeout(1500);
            try(Socket hu=receiver.accept()){
                hu.setSoTimeout(1500);phone.getOutputStream().write(53);
                check(hu.getInputStream().read()==53);hu.getOutputStream().write(71);
                check(phone.getInputStream().read()==71);
            }
        }
    }
    static void endpoints(Fixture f) throws Exception {
        // A different endpoint exists before the V039 listener.
        try(ServerSocket decoy=local(0);ServerSocket actual=local(7000)) {
            Radio builtin=new Radio(SSID,KEY,LOOP,149);
            byte[] frame=f.refresh(10000);
            exchange(builtin,frame,actual);
            check(!builtin.accepts(frame,decoy.getLocalPort()));
            check(!new Radio(SSID,"OtherFixtureKey",LOOP,149).accepts(frame,7000));
            check(!new Radio(SSID,KEY,LOOP,36).accepts(frame,7000));
            check(!new Radio(SSID,KEY,"127.0.0.2",149).accepts(frame,7000));
            // Use the actual production address prioritization, independent of interface enumeration.
            StartSession.testBuiltInAddresses=StartSession.selectAddresses(Arrays.asList(
                InetAddress.getByName("10.9.0.1"),InetAddress.getByName("fe80::73")));
            Radio v6=new Radio(SSID,KEY,InetAddress.getByName("fe80::73").getHostAddress(),149);
            exchange(v6,f.refresh(10200),actual);
            StartSession.testBuiltInAddresses=StartSession.selectAddresses(Arrays.asList(InetAddress.getByName("10.9.0.1")));
            exchange(new Radio(SSID,KEY,"10.9.0.1",149),f.refresh(10400),actual);
            BootstrapGuardTestRunner.FakeApLease lease=new BootstrapGuardTestRunner.FakeApLease();
            lease.ssid="Fixture_External";lease.psk="ExternalFixtureKey";lease.channel=0;
            lease.iface="wlan72";lease.ipv4="10.9.2.1";StartSession.testExternalLease=lease;
            frame=f.refresh(10600);
            exchange(new Radio(lease.ssid,lease.psk,lease.ipv4,-1),frame,actual);
            check(!builtin.accepts(frame,7000));
        }
    }
    static byte[] delivered(Fixture f, String mode) throws Exception {
        java.lang.reflect.Method gate=Class.forName("kr.danpung.DanpungThemeGate").getDeclaredMethod(
                "supported",File.class,File.class,File.class);
        gate.setAccessible(true);
        boolean eligible=(Boolean)gate.invoke(null,new File(f.dir.getParentFile(),"cptheme.on"),f.dir,new File("/proc"));
        check(eligible != "absent".equals(mode));
        if (eligible) {
            File marker = new File(f.dir, "danpung-theme.gate");
            byte[] before = Files.readAllBytes(marker.toPath());
            java.lang.reflect.Method boundGate = gate.getDeclaringClass().getDeclaredMethod(
                    "supported", File.class, File.class, File.class, boolean.class);
            boundGate.setAccessible(true);
            check(!(Boolean)boundGate.invoke(null, new File(f.dir.getParentFile(), "cptheme.on"), f.dir, new File("/proc"), false));
            String[] diagnostic = android.os.SystemProperties.get("sys.danpung.themegate").split(";");
            check(diagnostic.length == 7 && "0".equals(diagnostic[3]) && "1".equals(diagnostic[4]));
            check(Arrays.equals(before, Files.readAllBytes(marker.toPath())));
        }
        Process p = new ProcessBuilder(System.getProperty("bridge"),mode,
                Long.toString(android.os.SystemClock.nowMs/1000))
                .directory(f.dir).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(InputStream in=p.getInputStream()){
            for(int b; (b=in.read())>=0;)out.write(b);
        }
        check(p.waitFor()==0);
        return out.toByteArray();
    }
    static void delay(Fixture f) throws Exception {
        BootstrapGuardTestRunner.writeFile(new File(f.dir,CpLayoutDiag.REC_REQUEST),"1 1 1 1\n");
        int delay=Integer.parseInt(System.getProperty("delay","2400"));
        try(ServerSocket actual=local(7000)) {
            if(delay>0) {
                StartSession.testBuiltInAddresses=Collections.emptyList();
                check(f.refresh(10000)==null && f.w.isBootstrapActive() && f.w.maxObservedTx()==1);
                check(delivered(f,"absent").length==0);
                check(f.refresh(9999+delay)==null && f.w.isBootstrapActive());
            }
            StartSession.testBuiltInAddresses=Collections.singletonList(LOOP);
            byte[] published=f.refresh(10000+delay);
            // A request must arrive. Updating an address file alone sends nothing.
            check(delivered(f,"refuse").length==0);
            byte[] sent=delivered(f,"accept");check(sent.length>0 && Arrays.equals(published,sent));
            String packet=System.getProperty("test.iap2.packet");
            if(packet!=null)Files.write(new File(packet).toPath(),published);
            exchange(new Radio(SSID,KEY,LOOP,149),sent,actual);
            check(f.w.isBootstrapActive() && f.w.maxObservedTx()==1 && CpLayoutDiag.currentGuardStrikes()==0);
            // The peer reached the original attempt. No new selection counter was injected.
            f.w.beginSession();check(f.w.acceptSessionStarted(1));check(!f.w.isBootstrapActive());
        }
    }
    static void revoked(Fixture f) throws Exception {
        try(ServerSocket actual=local(7000)){
            Radio a=new Radio(SSID,KEY,LOOP,149);byte[] old=f.refresh(10000);
            exchange(a,old,actual);
            StartSession.testExternalOwned=true;
            check(f.refresh(11000)==null);
            BootstrapGuardTestRunner.FakeApLease b=new BootstrapGuardTestRunner.FakeApLease();
            b.iface="wlan72";b.ssid="Fixture_Restarted";b.psk="NewFixtureKey";b.ipv4="10.9.3.1";b.channel=36;
            Radio current=new Radio(b.ssid,b.psk,b.ipv4,b.channel);
            StartSession.testExternalLease=b;byte[] external=f.refresh(11500);
            check(!current.accepts(old,7000) && !a.accepts(external,7000));exchange(current,external,actual);
            StartSession.testExternalLease=null;
            check(f.refresh(13000)==null);
            StartSession.testExternalOwned=false;
            check(!current.accepts(f.refresh(14000),7000));exchange(a,f.refresh(14100),actual);
        }
    }
    // The peer delays a single REGISTER by 60 virtual ms (no second selection).
    // Authentication is supplied by the conditional peer. This does not test MFi or H.264 decoding.
    static void start(Fixture f,boolean regRetry,int failure,File root) throws Exception {
        Radio radio=new Radio(SSID,KEY,LOOP,149);
        int tx=1;
        File request=new File(f.dir,CpLayoutDiag.REC_REQUEST);
        BootstrapGuardTestRunner.writeFile(request,"1 1 1 1\n");
        int ticks=10000;
        byte[] frame=f.refresh(ticks);
        check(f.w.isBootstrapActive());
        int accepted=0,verified=0,started=0;
        // In r1 the first unobserved boundary cannot be localized. Test both sides of accept.
        for(int round=0;round<(failure==0?1:2);round++){
            int fault=round==0 ? failure : 0;
            long origin=System.nanoTime();
            if(regRetry){
                // A busy host listener rejects the first bind. The registry is the peer
                // fixture; the production worker keeps the same attempt during the retry.
                boolean refused=false;
                try(ServerSocket busy=local(7000)){
                    try(ServerSocket duplicate=local(7000)){check(false);}
                    catch(BindException ex){refused=true;}
                }
                check(refused && f.w.isBootstrapActive());
            }
            try(ServerSocket actual=local(7000)) {
                if(regRetry){check(f.w.maxObservedTx()==tx);ticks+=60;}
                check(radio.accepts(frame,actual.getLocalPort()));
                if(fault!=1){ // Listen/association can succeed without an accepted iPhone socket.
                    try(Socket phone=new Socket(LOOP,actual.getLocalPort());Socket hu=actual.accept()){
                        phone.setSoTimeout(1500);hu.setSoTimeout(1500);accepted++;
                        if(fault!=2){
                            // Pair-verify command marker, accepted at the OEM authentication boundary.
                            phone.getOutputStream().write(1);check(hu.getInputStream().read()==1);verified++;
                            if(fault!=3){
                                phone.getOutputStream().write(2);check(hu.getInputStream().read()==2);
                                BootstrapGuardTestRunner.writeFile(new File(f.dir,CpLayoutDiag.REC_SETUP),
                                        "2 15 15 1 1 3 1 1 1 1 1 1 "+tx+" 1\n");
                                f.w.beginSession();check(f.w.acceptSessionStarted(1));started++;
                                byte[] h=new byte[128],body=new byte[389];h[0]=(byte)133;h[1]=1;
                                for(int i=0;i<body.length;i++)body[i]=(byte)(37*i+11);
                                phone.getOutputStream().write(h);phone.getOutputStream().write(body);
                                byte[] rx=new byte[h.length+body.length];new DataInputStream(hu.getInputStream()).readFully(rx);
                                Files.write(new File(root,"frame.bin").toPath(),rx);
                                System.out.println("TRACE attach fault="+failure+" attempt="+(round+1)
                                    +" register_retry="+(regRetry?1:0)+" virtual_ms="+(ticks-10000)
                                    +" loopback_elapsed_us="+((System.nanoTime()-origin)/1000)
                                    +" bytes="+rx.length);
                            }
                        }
                    }
                }
            }
            if(fault!=0){
                check(accepted==(fault==1?0:1) && verified==(fault==3?1:0) && started==0);
                check(!new File(root,"frame.bin").exists() && f.w.openSessions()==0);
                f.refresh(ticks+10000);f.refresh(ticks+10250);
                check(!f.w.isBootstrapActive() && CpLayoutDiag.currentGuardStrikes()==1);
                tx++;BootstrapGuardTestRunner.writeFile(request,"1 2 2 1\n");ticks+=12500;
                frame=f.refresh(ticks);check(f.w.isBootstrapActive() && f.w.maxObservedTx()==tx);
            }
        }
        check(started==1 && f.w.openSessions()==1 && f.w.maxObservedTx()==tx);
    }
    static void twoFailures(Fixture f,boolean restartGuard) throws Exception {
        List<Boolean> events=new ArrayList<Boolean>();
        DanpungTheme.testBootstrapFailHook=flag->events.add(flag);
        for(int tx=1;tx<=2;tx++){
            long t=10000+15000L*(tx-1);
            String record="1 "+tx+" "+tx+" 1\n";
            File request=new File(f.dir,CpLayoutDiag.REC_REQUEST);
            BootstrapGuardTestRunner.writeFile(request,record);
            byte[] offer=f.refresh(t);
            check(new Radio(SSID,KEY,LOOP,149).accepts(offer,7000));
            try(ServerSocket listener=local(7000)){
                if(tx==2)try(Socket phone=new Socket(LOOP,7000);Socket hu=listener.accept()){
                    // accept succeeded on this replay but the peer never supplies SETUP.
                    hu.setSoTimeout(1500);phone.getOutputStream().write(14);
                    check(hu.getInputStream().read()==14);
                }
            }
            // Duplicate callback for this tx never increments the incident count.
            BootstrapGuardTestRunner.writeFile(request,record);f.refresh(t+200);
            check(CpLayoutDiag.currentGuardStrikes()==tx-1 && f.w.isBootstrapActive());
            f.refresh(t+10000);f.refresh(t+10250);f.refresh(t+11000);
            check(CpLayoutDiag.currentGuardStrikes()==tx && f.w.ackedTx()==tx);
        }
        check(events.equals(Arrays.asList(false,true)) && !f.reply.exists() && DanpungTheme.healthGuarded());
        if(restartGuard) {
            // sys.* state survives a process-only restart. A new worker cannot re-advertise this offer.
            f.w.close();CpLayoutDiag.reset();
            f.w=new DanpungTheme.Worker(f.w.context,f.dir,new File(f.dir.getParentFile(),"cptheme.on"),
                    new File(f.dir.getParentFile(),"cpclimate.on"));
            f.w.channels=new ThemeChannels(f.dir);
            check(f.refresh(42000)==null && DanpungTheme.healthGuarded());
            // The native gate lets the stock sender proceed when the candidate offer is withdrawn.
            // Re-enable the paired features only on explicit idle retry.
            android.os.SystemProperties.set(DanpungTheme.PROP_RETRY,"q43");
            f.refresh(43000);
            if(DanpungTheme.healthGuarded())throw new AssertionError("retry state="+f.w.lastState+
                " why="+f.w.lastWhy+" strikes="+CpLayoutDiag.currentGuardStrikes());
            // The /info producer and climate marker are renewed after service restart.
            BootstrapGuardTestRunner.writeFile(new File(f.dir,DanpungClimate.READY),"4242\n");
            BootstrapGuardTestRunner.writeFile(new File(f.dir,"cpc-airplay"),"deviceID="+BootstrapGuardTestRunner.DEV_ID+
                  "\npi="+BootstrapGuardTestRunner.PAIR_ID+"\nsourceVersion="+BootstrapGuardTestRunner.SRC_VER+"\n");
            try(ServerSocket s=local(7000)){
                exchange(new Radio(SSID,KEY,LOOP,149),f.refresh(43200),s);
            }
        }
        DanpungTheme.testBootstrapFailHook=null;
    }
    static void dhcp(Fixture f,File root)throws Exception {
        // A DHCP association belonging to a different phone is never evidence of an accepted TCP session.
        try(ServerSocket listener=local(7000)){
            Radio r=new Radio(SSID,KEY,LOOP,149);
            check(r.accepts(f.refresh(10000),7000));
            byte[] unrelated={0x11,0x39,0,3},selected={0x11,0x39,0,1};
            try(DatagramSocket ap=new DatagramSocket(new InetSocketAddress(LOOP,0));DatagramSocket other=new DatagramSocket(new InetSocketAddress(LOOP,0))){
                other.send(new DatagramPacket(unrelated,unrelated.length,InetAddress.getByName(LOOP),ap.getLocalPort()));
                ap.setSoTimeout(1500);
                byte[] received=new byte[4];ap.receive(new DatagramPacket(received,4));
                check(Arrays.equals(received,unrelated) && !Arrays.equals(received,selected));
                check(f.w.openSessions()==0 && !new File(root,"frame.bin").exists());
            }
        }
        start(f,false,1,root);
    }
    public static void main(String[] args) throws Exception {
        File root=new File(args[1]);
        try(Fixture f=new Fixture(root)){
            if(args[0].equals("encoded"))endpoints(f);
            else if(args[0].equals("delay"))delay(f);
            else if(args[0].equals("revoked"))revoked(f);
            else if(args[0].startsWith("start"))start(f,args[0].equals("start-retry"),0,root);
            else if(args[0].startsWith("failure"))start(f,false,Integer.parseInt(args[0].substring(7)),root);
            else if(args[0].equals("boot1"))twoFailures(f,false);
            else if(args[0].equals("restart-guard"))twoFailures(f,true);
            else if(args[0].equals("dhcp"))dhcp(f,root);
            else throw new AssertionError();
        }
    }
}
