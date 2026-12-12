package com.ev6.cpwl;

import android.os.Handler;
import java.io.*;
import static com.ev6.cpwl.OwnerRegressionSuite.cp;
import static com.ev6.cpwl.OwnerRegressionSuite.owner;

/** 외부 ARM 시험이 쓴 DPS1 페이지를 제품의 판독·명령·구독 코드에서 읽는다. */
public class CpQueuePeer extends RouteSilence {
    static final long BASE=10001;
    static void initialize()throws Exception {
        CpScreenRecovery.init(true);
        q=cp.mSendCommandHandler;s=new Sender();c=s.ah.Ak;ms=10000;advance(0);
        Object req=DanpungProjectionOwner.routeRequest(s,s.ac,components(),true,false);
        check(req!=null && !DanpungProjectionOwner.routeReply(req,true,false));
        advance(1);input();write(476);
        s.ac.answer=()->{
            // Binder posts only for a successful Start to the recorded component.
            check(s.ac.connected && s.ac.starts>0);
            input(new Message(1,10,6,453));write(453);
        };
    }
    static void reply() {
        DanpungProjectionOwner.ScreenSample v=CpScreenRecovery.v.video(owner().generation);
        check(v!=null && cp.disconnects==0 && CpScreenRecovery.v.playCalls==0 &&
              CpScreenRecovery.v.mainAudioCalls==0 && CpScreenRecovery.v.enterCalls==0);
        System.out.println((ms-BASE)+" "+v.stream+" "+v.flags+" "+cp.take+" "+cp.ui+" "+
                           c.meters+" "+s.ac.starts+" "+c.clears);
        System.out.flush();
    }
    public static void main(String[] args) {
        try {
            CpScreenRecovery.file=new File(args[0]);initialize();reply();
            BufferedReader in=new BufferedReader(new InputStreamReader(System.in,"UTF-8"));
            String line;
            while((line=in.readLine())!=null){
                String[] pair=line.split(" ");long t=Long.parseLong(pair[0]);String op=pair[1];
                check(BASE+t>=ms);advance(BASE+t-ms);
                DanpungProjectionOwner.ScreenSample v=CpScreenRecovery.v.video(owner().generation);
                if(op.equals("stop")) {
                    check(v!=null && v.flags==15);
                    CpScreenRecovery.stop();
                }else if(op.equals("retire")) {
                    check(v!=null && v.flags==31 && cp.take==cp.ui+1);
                    CpScreenRecovery.v.screen=2;
                }else if(op.equals("frame")) {
                    check(v!=null && v.flags==3 && cp.take==cp.ui);
                    CpScreenRecovery.timeout=false;CpScreenRecovery.v.screen=1;
                }else if(op.equals("route")) {
                    input(new Message(1,10,6,431));write(431);
                }else if(op.equals("end")) {
                    input(new Message(1,1,8,0));check(!stop());
                    DanpungProjectionOwner.screenInterrupted();
                    advance(360000);
                    check(c.meters==0 && owner().screenTask==null && q.queue.isEmpty());
                    System.out.println("end");System.out.flush();return;
                }else check(op.equals("tick"));
                reply();
            }
        }catch(Exception e) {throw new AssertionError(e);}
    }
}
