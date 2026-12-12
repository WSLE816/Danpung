package com.ev6.cpwl;

import android.content.Intent;
import android.os.SystemProperties;
import static com.ev6.cpwl.OwnerRegressionSuite.*;

public final class CpLifecycleHistory {
    static final class Wire implements com.tcc.iap2.IIap2Service {
        int media,call,updates;
        public boolean Iap2SvcNowPlayingStart(){media++;return true;}
        public boolean Iap2SvcTelephonyStartCallState(){call++;return true;}
        public boolean Iap2SvcTelephonyStartUpdates(){updates++;return true;}
    }
    static void dialGuard(Wire wire){
        check(wire.call>=1 && wire.updates>=1,"stock call-state and call-update subscriptions");
        for(Intent i:cp.openedApps)check(!"android.intent.action.CALL".equals(i.action) &&
            !"android.intent.action.DIAL".equals(i.action),"unsolicited dial intent");
    }
    static void calls(){
        for(String policy:new String[]{"","0","1"})for(int active:new int[]{0,1}){
            reset(false);Bridge.sCpWireless=true;Bridge.sCpClient=true;Bridge.sSession=true;Bridge.sAddr=A;
            boolean keep="1".equals(policy);
            SystemProperties.set("persist.danpung.cp.keepbt",policy);
            DanpungProjectionOwner.keepBtRead=false;
            Wire w=new Wire();Bridge.sIap2=w;
            publishSession(A,IDA);advance(500);
            check(DanpungProjectionOwner.keepWirelessBt()==keep,"first CP keep-BT");
            // A late transport-end for the other phone cannot disconnect the in-call controller.
            FakeAutoOps p=new FakeAutoOps();p.foreground=true;p.mainAudio=1;
            p.phoneCall=1;p.callStatus=active==0?1:2;
            DanpungProjectionOwner.AutoCarPlay.useOps(p);
            Object svc=new Object();DanpungProjectionOwner.cpAutoActivated(svc,1);
            DanpungProjectionOwner.cpAutoScreenEnabled(svc);
            DanpungProjectionOwner.onIap2Connected(5);
            DanpungProjectionOwner.onSppDownDetach(B);
            check(owner().active!=null && A.equals(owner().active.address) && cp.disconnects==0,
                  "other phone transport end disturbed the call owner");
            p.clock.advance(3000);
            check(p.playCalls==0 && p.focusCalls==0 && p.mainAudioCalls==0,"call owns media window");
            dialGuard(w);
            p.phoneCall=0;p.callStatus=0;
            // OEM main audio / peer media have resumed; no duplicate Play is allowed.
            p.musicPlaying=true;DanpungProjectionOwner.cpAutoScreenEnabled(svc);
            p.clock.advance(5000);advance(500);dialGuard(w);
            check(p.musicPlaying && p.playCalls==0 && p.focusCalls==0,"do not toggle resumed music");
            publishSession(B,IDB);Bridge.sAddr=B;advance(1500);
            DanpungProjectionOwner.onSppDownDetach(A);
            // A delayed old transport-end after B's confirmed activation must not republish A as current.
            check(owner().active!=null && B.equals(owner().active.address),"current phone B");
            check(DanpungProjectionOwner.keepWirelessBt()==keep && w.media>=1,"media and keep-BT policy");
            dialGuard(w);DanpungProjectionOwner.cpAutoFinalized(svc);
            DanpungProjectionOwner.AutoCarPlay.useOps(null);
        }
        System.out.println("two phones, incoming/outgoing guards, keep-BT and observed resumed media passed");
    }
    static void present(String kind,int completed){
        reset(false);Bridge.sCpWireless=true;publishSession(A,IDA);
        FakeAutoOps p=new FakeAutoOps();p.foreground=kind.equals("stalled");
        p.sample=new DanpungProjectionOwner.ScreenSample(1,1,completed==0?1:kind.equals("stalled")?15:3);
        p.mainAudio=1;p.musicPlaying=true;
        Object svc=new Object();DanpungProjectionOwner.AutoCarPlay.useOps(p);
        DanpungProjectionOwner.cpAutoActivated(svc,1);
        if(completed>0)DanpungProjectionOwner.cpAutoScreenEnabled(svc);
        p.clock.advance(3500);
        check(p.playCalls==0 && p.focusCalls==0,"never restart music for video");
        System.out.println("frames="+completed+" enter="+p.enterCalls);
        DanpungProjectionOwner.cpAutoFinalized(svc);DanpungProjectionOwner.AutoCarPlay.useOps(null);
    }
    static void churn(boolean diag) {
        reset(false);
        SystemProperties.set("persist.danpung.log",diag?"1":"0");
        int max=0, publishedA=0,publishedB=0;
        for(int i=0;i<64;i++){
            String addr=i%4==2?B:A,id=i%4==2?IDB:IDA;
            DanpungProjectionOwner.actions.connectPP(1,addr,id,1);drain();
            DanpungProjectionOwner.actions.cancelConnectionPP(1,addr,id,1);drain();
            check(owner().pendingAttempt==null && owner().explicitConnect==null,"cancel leaves no connect reservation");
            DanpungProjectionOwner.actions.connectPP(1,addr,id,1);drain();
            publishSession(addr,id);
            check(owner().active!=null && addr.equals(owner().active.address),"matching peer");
            if(addr.equals(A))publishedA++;else publishedB++;
            DanpungProjectionOwner.finalized(cp,1);dipo.active=false;DanpungProjectionOwner.status(cp,0);drain();
            if(i%3==0)DanpungProjectionOwner.status(cp,0);
            advance(65000);
            check(owner().pendingAttempt==null && owner().deferredAttempt==null &&
                  owner().explicitConnect==null && owner().connectRequest==null,"no pending connect");
            max=Math.max(max,Bridge.sHandler.queue.size());
            check(max<=1,"unbounded handler queue");
        }
        System.out.println("A="+publishedA+" B="+publishedB+" pending="+Bridge.sHandler.queue.size()+" peak="+max+
                " end="+pp.status4Calls+" up="+pp.status3Calls);
    }
    public static void main(String[] args) {
        if(args[0].equals("calls"))calls();
        else if(args[0].equals("churn"))churn(Boolean.parseBoolean(args[1]));
        else present(args[0],Integer.parseInt(args[1]));
    }
}
