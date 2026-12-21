// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import android.content.Context;
import android.os.SystemProperties;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import kr.danpung.usbexisting.PackageApRuntime;

/** 모델·수집 설정을 같은 작업자에 유지한 첫 연결과 정상 종료 후 재연결. */
public final class PackageSession {
    static void check(boolean pass,String reason){if(!pass)throw new AssertionError(reason);}
    static void frame(ServerSocket server,File folder,int session)throws Exception{
        check(folder.mkdir(),"session directory");
        try(Socket phone=new Socket("127.0.0.1",server.getLocalPort());Socket hu=server.accept()){
            hu.setSoTimeout(1500);byte[] src=new byte[517];src[0]=(byte)133;src[1]=1;src[8]=(byte)session;
            for(int i=128;i<src.length;i++)src[i]=(byte)(37*(i-128)+11);
            phone.getOutputStream().write(src);
            byte[] rx=new byte[src.length];new DataInputStream(hu.getInputStream()).readFully(rx);
            check(Arrays.equals(src,rx),"peer frame");Files.write(new File(folder,"frame.bin").toPath(),rx);
        }
    }
    static byte[] refresh(DanpungTheme.Worker w,File reply,long time)throws Exception{
        CpLayoutDiag.testNow=time;w.refresh();
        return reply.isFile()?Files.readAllBytes(reply.toPath()):null;
    }
    public static void main(String[] a)throws Exception {
        File root=new File(a[0]),flags=new File(root,"data/nemesis/danpung-control");
        File dir=new File(root,"dipo");check(dir.mkdir(),"private directory");
        for(File p:Objects.requireNonNull(new File(root,"props").listFiles()))
            SystemProperties.set(p.getName(),Files.readAllLines(p.toPath()).get(0));
        boolean logs=a[2].equals("on"),compact=a[1].equals("ax1");
        check(AaDiag.on()==logs,"packaged log setting not applied");
        File theme=new File(flags,"cptheme.on"),climate=new File(flags,"cpclimate.on");
        check(theme.isFile() && climate.isFile() && DanpungTheme.enabled(climate,theme),"paired settings");
        DanpungClimate.up=true;DanpungClimate.compact=compact;
        DanpungClimate.projectionWidthPx=DanpungClimate.screenWidthPx=compact?1280:1920;
        check(DanpungTheme.enabled(climate,theme)!=compact,"screen admission");
        BootstrapGuardTestRunner.FakeWifiConfigV039 c=new BootstrapGuardTestRunner.FakeWifiConfigV039();
        c.ConnectivitySSID=AttachHistory.SSID;c.ConnectivityPSK=AttachHistory.KEY;c.channel=149;
        BootstrapGuardTestRunner.FakeWifiManager wm=new BootstrapGuardTestRunner.FakeWifiManager();wm.config=c;
        Context ctx=new Context();ctx.filesDir=dir;ctx.wifiService=wm;
        StartSession.testBuiltInAddresses=Collections.singletonList("127.0.0.1");
        File reply=new File(dir,DanpungTheme.REPLY),id=new File(dir,DanpungTheme.IDENTITY);
        BootstrapGuardTestRunner.writeFile(new File(dir,DanpungClimate.READY),"4242\n");
        final String identity="deviceID="+BootstrapGuardTestRunner.DEV_ID+"\npi="+BootstrapGuardTestRunner.PAIR_ID+
                             "\nsourceVersion="+BootstrapGuardTestRunner.SRC_VER+"\n";
        CpLayoutDiag.sink=null;CpLayoutDiag.testWanted=1;CpLayoutDiag.testNow=10000;
        CpLayoutDiag.attached(dir,false);
        DanpungTheme.Worker w=new DanpungTheme.Worker(ctx,dir,theme,climate);
        PackageApRuntime provider=new PackageApRuntime();
        try(ServerSocket receiver=AttachHistory.local(7000)){
            for(int i=1;i<=2;i++){
                int t=20000*i;
                if(i==1)provider.external();else provider.builtinAgain();
                BootstrapGuardTestRunner.writeFile(id,identity);
                byte[] offer=refresh(w,reply,t);
                int[] facts=w.publishedFacts;
                if(compact){
                    check(offer==null && !new File(dir,DanpungTheme.READY).exists() && facts==null
                            && w.channels()==null, "compact session must remain stock");
                    // Exercise the AP resolver independently. This control is
                    // never published by the compact receiver.
                    facts=new int[9];
                    offer=StartSession.build(ctx,dir,facts);
                    check(!reply.exists(),"AP lookup must not publish a theme");
                }else check(offer != null && new File(dir, DanpungTheme.READY).isFile(), "theme offer missing");
                AttachHistory.Radio radio=i==1?new AttachHistory.Radio("PackageExternal","SyntheticRadioKey",
                    "10.9.8.1",36):new AttachHistory.Radio(AttachHistory.SSID,AttachHistory.KEY,"127.0.0.1",149);
                AttachHistory.exchange(radio,offer,receiver);
                check((i==1)==(facts[0]==4),"wrong AP owner");
                w.beginSession();check(w.acceptSessionStarted(1),"session start");
                frame(receiver,new File(root,"session"+i),i);
                CpLayoutDiag.testNow=t+5000;
                check(w.finishSession(1,0) && w.openSessions()==0,"finalize before reconnect");
            }
            check(logs==android.util.Log.sawSession,"session collection did not follow packaged setting");
        }finally{w.close();provider.close();}
    }
}
