package com.ev6.cpwl;

import java.io.*;
import java.nio.*;
import android.os.Handler;
import com.daudio.app.dipo.telechips.CarPlayService;
import static com.ev6.cpwl.OwnerRegressionSuite.*;

/** The actual scheduling, private state reader and command adapter run in the JVM.
 * The peer will report transfer only following a screen request and does not
 * deliver a new frame until the authenticated physical teardown and RequestUI. */
public class CpScreenRecovery {
    static File file;
    static int serial;
    static boolean timeout;
    static class Dipo {public final Object jV=new Object();}
    static class Listener {public final Dipo R=new Dipo();}
    static Listener listener;
    static class Video extends FakeAutoOps {
        final DanpungProjectionOwner.AutoCarPlayReflect adapter=new DanpungProjectionOwner.AutoCarPlayReflect();
        boolean frontCamera;
        int race, reads;
        boolean enterEnabled=true;
        public String prop(String key){return key.endsWith("autoenter")&&!enterEnabled?"0":"1";}
        public int getScreen(Object service) {
            int result=super.getScreen(service);
            if(race==1)phoneCall=1;
            if(race==2)rearView=true;
            if(race==3)enterEnabled=false;
            if(race==4)vehicleScreen="stock.map";
            return result;
        }
        public DanpungProjectionOwner.ScreenSample video(long gen){
            DanpungProjectionOwner.ScreenSample sample=adapter.video(gen);
            if(++reads==2){
                if(race==5)rearView=true;
                if(race==6)screen=2;
                if(race==7)frontCamera=true;
                if(race==8)activated=false;
            }
            return sample;
        }
        public Handler commandHandler(CarPlayService s){return adapter.commandHandler(s);}
        public boolean videoCommand(DanpungProjectionOwner.ScreenTask task,int cmd){
            return adapter.videoCommand(task,cmd);
        }
        public boolean videoSafe(Object svc,boolean stopped){return !frontCamera && timeout==stopped;}
    }
    static Video v;
    static void page(int offer,int stream,int flags) throws Exception {
        byte[] data=new byte[32];serial+=2;
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(0x44505331).putLong(12345L)
            .putInt(serial).putInt(offer).putInt(stream).putInt(flags).putInt(serial);
        try(FileOutputStream out=new FileOutputStream(file)){out.write(data);}
    }
    static void init(boolean external) throws Exception {
        reset(false);serial=0;timeout=false;listener=new Listener();
        owner().screenChannel=new DanpungProjectionOwner.ScreenChannel(file,12345L);
        if(!external)page(1,0,0);
        Bridge.sCpWireless=true;publishSession(A,IDA);
        v=new Video();v.foreground=true;v.mainAudio=1;v.musicPlaying=true;
        DanpungProjectionOwner.AutoCarPlay.useOps(v);
        check(owner().screenOffer==1,"creation receipt");
    }
    static void tick(long ms){
        DanpungProjectionOwner.testMonoNs+=ms*1000000L;
        cp.mSendCommandHandler.advance(ms);
    }
    static void stop(){
        timeout=true;
        DanpungProjectionOwner.screenTimeout(listener);
        DanpungProjectionOwner.screenStopped(listener);
    }
    static void reader(String binary,String scenario)throws Exception{
        Process p=new ProcessBuilder(binary,scenario).start();
        String out=new BufferedReader(new InputStreamReader(p.getInputStream())).readLine();
        check(p.waitFor()==0 && "1".equals(out),"actual frame boundary");
    }
    static void recover(String binary)throws Exception{
        init(false);reader(binary,"complete");page(1,1,3);
        for(int i=1;i<=2;i++){
            reader(binary,"stalled");page(1,i,15);stop();
            DanpungProjectionOwner.screenStopped(listener);tick(349);
            check(cp.take==i-1 && cp.ui==i-1,"debounce and duplicate");
            tick(1);check(cp.take==i && cp.ui==i-1,"screen-only command");
            v.screen=2;
            check(!DanpungProjectionOwner.holdScreenEcho(new Object(),true),"different UI listener");
            check(DanpungProjectionOwner.holdScreenEcho(listener.R.jV,true),"preserve foreground on self transfer");
            check(!DanpungProjectionOwner.holdScreenEcho(listener.R.jV,true),"single echo only");
            tick(100);check(cp.ui==i-1,"mode ACK alone must not reopen");
            page(1,i,31);tick(100);check(cp.ui==i,"RequestUI once");
            page(1,i+1,1);reader(binary,"complete");page(1,i+1,3);
            timeout=false;v.screen=1;
            check(DanpungProjectionOwner.staleScreenEnd(listener),"late callback cannot clear new worker");
            DanpungProjectionOwner.screenStopped(listener);
            check(v.video(owner().generation).stream==i+1 && v.video(owner().generation).flags==3,"new complete frame");
        }
        tick(1000);
        check(cp.untake==0 && cp.keyFrame==0 && v.playCalls==0 && v.mainAudioCalls==0 && v.enterCalls==0 && cp.disconnects==0,"isolation");
        System.out.println("reopen=2 manual=0 key=0 audio=0");
    }
    static void guards() throws Exception {
        init(false);page(1,1,1);v.foreground=false;
        DanpungProjectionOwner.cpAutoActivated(listener.R,1);v.clock.advance(1200);
        check(v.enterCalls==0,"background with ownership but no frame");
        page(1,1,3);v.clock.advance(250);check(v.enterCalls==1,"late first display");
        init(false);page(1,1,1);v.foreground=false;
        DanpungProjectionOwner.cpAutoActivated(listener.R,1);v.clock.advance(1200);
        v.vehicleScreen="stock.map";page(1,1,3);v.clock.advance(4000);
        check(v.enterCalls==0,"user changed destination during first-frame wait");
        init(false);page(1,1,1);v.foreground=false;
        DanpungProjectionOwner.cpAutoActivated(listener.R,1);v.clock.advance(11000);
        check(v.enterCalls==0 && v.clock.queue.isEmpty(),"missing frame settles");
        for(int stage=0;stage<2;stage++)for(int fault=0;fault<13;fault++){
            init(false);page(1,1,15);stop();
            if(stage==1){tick(350);check(cp.take==1,"take");v.screen=2;page(1,1,31);}
            if(fault==0)v.foreground=false;
            if(fault==1)v.rearView=true;
            if(fault==2)v.phoneCall=1;
            if(fault==3)v.callStatus=1;
            if(fault==4)v.frontCamera=true;
            if(fault==5)v.screenOn=false;
            if(fault==6)DanpungProjectionOwner.aaStatusOverride=6;
            if(fault==7)DanpungProjectionOwner.screenInterrupted();
            if(fault==8)page(1,2,3);
            if(fault==9)page(1,1,32);
            if(fault==10)publishSession(B,IDB);
            if(fault==11)check(file.delete(),"drop mailbox");
            if(fault==12)owner().screenChannel=new DanpungProjectionOwner.ScreenChannel(file,77L);
            tick(400);check(cp.take==stage && cp.ui==0,"unsafe command guard "+fault);
        }
        for(int phase:new int[]{0,1,3,5,7,13,31,32}){
            init(false);page(1,1,phase);stop();tick(350);check(cp.take==0,"no valid timeout or no first video");
        }
        init(false);page(1,1,15);timeout=true;
        DanpungProjectionOwner.screenStopped(listener);DanpungProjectionOwner.screenTimeout(listener);
        tick(2400);check(cp.take==0,"reverse callback order");
        init(false);page(1,1,15);stop();tick(350);v.screen=2;
        for(int i=0;i<24;i++)tick(100);
        check(cp.ui==0 && cp.untake==1 && owner().screenTask==null,"no partial teardown: release original Take");
        init(false);page(1,1,15);stop();tick(350);page(1,1,31);tick(4400);
        check(cp.ui==0 && owner().screenTask==null,"no actual mode ACK");
        init(false);page(1,1,15);cp.result=-1;stop();tick(350);
        check(cp.take==1 && cp.ui==0 && owner().screenTask==null,"Take rejected");
        init(false);page(1,1,15);stop();tick(350);page(1,1,31);v.screen=2;cp.result=-1;
        tick(100);tick(4000);check(cp.ui==1 && cp.untake==1 && owner().screenTask==null,"UI rejected: no retries or retained suppression");
        check(!DanpungProjectionOwner.holdScreenEcho(listener.R.jV,true),"manual selection must still work");
        init(false);page(1,1,15);stop();tick(350);page(1,1,31);v.screen=2;
        tick(100);tick(1000);check(cp.ui==1 && cp.untake==1,"UI accepted without progress: return ownership once");
        init(false);page(1,1,15);stop();tick(350);page(1,1,31);v.screen=2;
        tick(100);DanpungProjectionOwner.screenInterrupted();tick(1000);
        check(cp.untake==0,"new user command has priority over rollback");
        init(false);page(1,1,15);stop();tick(350);v.screen=2;v.rearView=true;
        check(!DanpungProjectionOwner.holdScreenEcho(listener.R.jV,true),"never hold rear camera");
        tick(100);check(cp.untake==0 && cp.ui==0,"camera wins");
        init(false);page(1,1,15);stop();tick(40000);
        check(cp.take==0 && owner().screenTask==null,"delayed command queue cannot issue old request");
        init(false);page(1,1,15);stop();tick(350);page(1,1,31);v.screen=2;tick(20000);
        check(cp.ui==0 && cp.untake==0 && owner().screenTask==null,"delayed ACK cannot reopen UI");
        init(false);page(1,1,3);
        owner().screenEvent(listener.R,3);tick(350);check(cp.keyFrame==1 && cp.take==0,"live decoder");
        owner().screenEvent(listener.R,3);tick(500);check(cp.keyFrame==1,"keyframe rate");
        init(false);page(1,1,3);owner().screenEvent(listener.R,3);
        tick(65);DanpungProjectionOwner.screenInterrupted();tick(350);check(cp.keyFrame==0,"normal user switch");
        init(false);page(1,1,3);publishSession(B,IDB);check(owner().screenOffer==0,"old offer cannot be reused");
    }
    // Optional private ARM peer: every transition reads the actual DPS1 receipt.
    static void peer() throws Exception {
        init(true);
        BufferedReader in=new BufferedReader(new InputStreamReader(System.in));
        System.out.println("bound");System.out.flush();
        for(String line;(line=in.readLine())!=null;){
            if(line.equals("stalled")){stop();tick(350);}
            if(line.equals("decoder")){owner().screenEvent(listener.R,3);tick(350);}
            if(line.equals("retired")){
                v.screen=2;
                check(DanpungProjectionOwner.holdScreenEcho(listener.R.jV,true),"own UI echo");
                tick(100);
            }
            if(line.equals("frame")){v.screen=1;timeout=false;}
            DanpungProjectionOwner.ScreenSample s=v.video(owner().generation);
            check(s!=null,"missing native receipt");
            System.out.println(s.stream+" "+s.flags+" "+cp.take+" "+cp.ui+" "+cp.keyFrame+" "+cp.disconnects);
            System.out.flush();
        }
    }
    static void decodeFilter() throws Exception {
        // 1. Valid error codes {1, 2, 3} fire ForceKeyFrame at 350 ms and obey 2000 ms rate limit.
        for(int err:new int[]{1,2,3}){
            init(false);page(1,1,3);
            DanpungProjectionOwner.screenDecodeFailure(cp,err);
            tick(349);check(cp.keyFrame==0 && cp.take==0,"keyframe debounce err="+err);
            tick(1);check(cp.keyFrame==1 && cp.take==0,"valid err fires ForceKeyFrame at 350ms: "+err);
            // Rate-limited within 2000 ms of the first event.
            DanpungProjectionOwner.screenDecodeFailure(cp,err);
            tick(500);check(cp.keyFrame==1,"rate-limited within 2000ms err="+err);
            // Fires again once >= 2000 ms have passed since the first event.
            tick(1500);
            DanpungProjectionOwner.screenDecodeFailure(cp,err);
            tick(350);check(cp.keyFrame==2 && cp.take==0,"second keyframe after 2000ms err="+err);
        }
        // 2. Non-failure / out-of-range codes {0, -1, 4, MIN_VALUE, MAX_VALUE}: 0 keyframes.
        int[] rejected={0,-1,4,Integer.MIN_VALUE,Integer.MAX_VALUE};
        for(int err:rejected){
            init(false);page(1,1,3);
            DanpungProjectionOwner.screenDecodeFailure(cp,err);
            tick(400);
            check(cp.keyFrame==0 && cp.take==0 && owner().screenTask==null,"rejected err must be no-op: "+err);
        }
        DanpungProjectionOwner.screenDecodeFailure(null,0);
        // 3. Zero rate-limit poisoning when err=0 precedes err=1 by 10 ms.
        init(false);page(1,1,3);
        DanpungProjectionOwner.screenDecodeFailure(cp,0);
        tick(10);
        check(cp.keyFrame==0 && owner().screenTask==null,"err=0 must not arm keyframe");
        DanpungProjectionOwner.screenDecodeFailure(cp,1);
        tick(350);
        check(cp.keyFrame==1 && cp.take==0,"err=0 must not poison rate-limit for err=1 10ms later");
        // 4. Zero interference with active WAIT_STOP -> TAKE recovery.
        init(false);page(1,1,15);timeout=true;
        DanpungProjectionOwner.screenTimeout(listener);
        check(owner().screenTask!=null && owner().screenTask.stage==DanpungProjectionOwner.ScreenTask.WAIT_STOP,"WAIT_STOP armed");
        for(int err:rejected) DanpungProjectionOwner.screenDecodeFailure(cp,err);
        check(owner().screenTask!=null && owner().screenTask.stage==DanpungProjectionOwner.ScreenTask.WAIT_STOP && cp.keyFrame==0,
              "rejected err codes must not disturb WAIT_STOP");
        DanpungProjectionOwner.screenStopped(listener);
        tick(350);
        check(cp.take==1 && cp.keyFrame==0,"WAIT_STOP -> TAKE completes cleanly");
        System.out.println("decode_filter=ok valid=1,2,3 rejected=0,-1,4,min,max");
    }
    static void replayColdBoot(int at, boolean oddSeqAt1200, boolean preOfferZeroSeq,
                               boolean userSwitched, int expectedEnter) throws Exception {
        init(false);
        if (preOfferZeroSeq) {
            byte[] zero = new byte[32];
            ByteBuffer.wrap(zero).order(ByteOrder.LITTLE_ENDIAN).putInt(0x44505331).putLong(12345L);
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(zero); }
        } else {
            page(1, 1, 1);
        }
        v.foreground = false;
        DanpungProjectionOwner.cpAutoActivated(listener.R, 1);
        if (oddSeqAt1200) {
            v.clock.advance(1199);
            try (RandomAccessFile f = new RandomAccessFile(file, "rw")) {
                f.seek(12);
                f.writeByte((serial + 1) & 0xff);
            }
            v.clock.advance(1);
            v.clock.advance(at - 1200);
        } else if (userSwitched) {
            v.clock.advance(2000);
            v.vehicleScreen = "stock.map";
            v.clock.advance(at - 2000);
        } else {
            v.clock.advance(at);
        }
        page(1, 1, 3);
        v.clock.advance(30000);
        check(v.video(owner().generation) != null && v.video(owner().generation).flags == 3,
              "ready state visible after frame at=" + at);
        check(v.enterCalls == expectedEnter && cp.disconnects == 0 && v.clock.queue.isEmpty(),
              "coldBoot at=" + at + " odd=" + oddSeqAt1200 + " zero=" + preOfferZeroSeq
              + " switched=" + userSwitched + " enter=" + v.enterCalls + " expected=" + expectedEnter
              + " q=" + v.clock.queue.size());
    }
    static void coldBootFirstFrame() throws Exception {
        replayColdBoot(1201, false, false, false, 1);
        replayColdBoot(1201, true, false, false, 1);
        replayColdBoot(2500, false, true, false, 1);
        replayColdBoot(4199, false, false, false, 1);
        replayColdBoot(4201, false, false, false, 1);
        replayColdBoot(9500, false, false, false, 1);
        replayColdBoot(10199, false, false, false, 1);
        replayColdBoot(10201, false, false, false, 0);
        replayColdBoot(4201, false, false, true, 0);
        System.out.println("cold_boot_first_frame=ok cases=9");
    }
    static void firstFrameRetryGuard() throws Exception {
        // 1. DelayedEntry reproducer: onScreenInterrupted at +500/+1400/+6100 ms with frontCamera & mode in {1, 2, -1}.
        for (int ms : new int[]{500, 1400, 6100}) {
            for (int mode : new int[]{1, 2, -1}) {
                init(false);
                page(1, 1, 1);
                v.foreground = false;
                DanpungProjectionOwner.cpAutoActivated(listener.R, 1);
                v.clock.advance(ms);
                v.frontCamera = true;
                DanpungProjectionOwner.screenInterrupted();
                v.screen = mode;
                v.clock.advance(30000);
                check(v.enterCalls == 0 && v.clock.queue.isEmpty(),
                        "DelayedEntry ms=" + ms + " mode=" + mode + " enter=" + v.enterCalls);
            }
        }
        // 2. Ownership loss without screenInterrupted (mode=2 vehicle, -1 lookup error, 0 DISABLE), even if restored later!
        for (int ms : new int[]{1400, 6100}) {
            for (int mode : new int[]{0, 2, -1}) {
                init(false);
                page(1, 1, 1);
                v.foreground = false;
                DanpungProjectionOwner.cpAutoActivated(listener.R, 1);
                v.clock.advance(ms);
                v.screen = mode;
                v.clock.advance(500); // next 250ms retry observes lost ownership and cancels retry
                v.screen = 1;
                page(1, 1, 3);
                v.clock.advance(30000);
                check(v.enterCalls == 0 && v.clock.queue.isEmpty(),
                        "ownership loss ms=" + ms + " mode=" + mode + " enter=" + v.enterCalls);
            }
        }
        // 3. Silent frontCamera, rearView, foreground switch, LOST stream, and session switch at 6100ms -> 0 enter!
        for (int fault = 0; fault < 5; fault++) {
            init(false);
            page(1, 1, 1);
            v.foreground = false;
            DanpungProjectionOwner.cpAutoActivated(listener.R, 1);
            v.clock.advance(6100);
            if (fault == 0) v.frontCamera = true;
            if (fault == 1) v.rearView = true;
            if (fault == 2) v.vehicleScreen = "stock.map";
            if (fault == 3) page(1, 1, 15); // LOST
            if (fault == 4) publishSession(B, IDB);
            v.clock.advance(500);
            if (fault == 0) v.frontCamera = false;
            if (fault == 1) v.rearView = false;
            if (fault != 3) page(1, 1, 3);
            v.clock.advance(30000);
            check(v.enterCalls == 0 && v.clock.queue.isEmpty(),
                    "silent retry fault=" + fault + " enter=" + v.enterCalls);
        }
        // 4. All 9 coldBootFirstFrame recoveries remain intact.
        coldBootFirstFrame();
        System.out.println("first_frame_retry_guard=ok");
    }
    static void wirelessInitialEnterOwnerSwitchGuard() throws Exception {
        // P2-3: Owner switch A -> B at +500ms without B activation must block A's 1,200ms STAGE_ENTER
        // across ALL getScreen values (0, 1, 2), while unchanged owner still enters once on screen=0,2.
        for (int screenVal : new int[]{0, 1, 2}) {
            init(false);
            page(1, 1, 3);
            v.foreground = false;
            v.screen = screenVal;
            DanpungProjectionOwner.cpAutoActivated(listener.R, 1);
            v.clock.advance(500);
            // Switch owner A -> B without calling cpAutoActivated for B (stock active flag stays true).
            publishSession(B, IDB);
            v.clock.advance(5000);
            check(v.enterCalls == 0,
                    "owner switch A->B must block initial STAGE_ENTER for screen=" + screenVal + " got=" + v.enterCalls);
        }
        // Control: same owner with screen=0 or 2 still enters once cleanly at +1,200ms.
        for (int screenVal : new int[]{0, 2}) {
            init(false);
            page(1, 1, 3);
            v.foreground = false;
            v.screen = screenVal;
            DanpungProjectionOwner.cpAutoActivated(listener.R, 1);
            v.clock.advance(1500);
            check(v.enterCalls == 1,
                    "same owner initial STAGE_ENTER must still succeed for screen=" + screenVal + " got=" + v.enterCalls);
        }
        // The OEM getters may synchronously publish a changed guard before
        // returning. Include first activation, without a prior ResumeIntent.
        String missed="";
        for(int stage=0;stage<3;stage++)for(int race=0;race<=(stage==0?4:8);race++) {
            init(false);
            boolean retry=stage==2;
            page(1,1,retry?1:3);
            v.foreground=false;
            v.screen=stage==0?2:1;
            DanpungProjectionOwner.cpAutoActivated(listener.R,1);
            if(retry){v.clock.advance(1300);page(1,1,3);}
            v.race=race;v.reads=0;
            v.clock.advance(30000);
            if(v.enterCalls!=(race==0?1:0))missed+=" "+stage+"/"+race+"="+v.enterCalls;
        }
        check(missed.length()==0,"late guard during screen or frame read"+missed);
        System.out.println("wireless_initial_enter_owner_switch=ok screens=0,1,2");
    }
    public static void main(String[] args)throws Exception{
        file=new File(args[0],"screen-state");
        if(args[1].equals("peer")){peer();return;}
        if(args[1].equals("decode-filter")){decodeFilter();return;}
        if(args[1].equals("cold-boot-first-frame")){coldBootFirstFrame();return;}
        if(args[1].equals("first-frame-retry-guard")){firstFrameRetryGuard();return;}
        if(args[1].equals("owner-switch-enter-guard")){wirelessInitialEnterOwnerSwitchGuard();return;}
        recover(args[1]);guards();
    }
}
