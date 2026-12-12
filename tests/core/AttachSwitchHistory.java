// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import android.os.Message;
import java.util.Arrays;
import static kr.danpung.usbexisting.WirelessSwitchRegressionTest.*;

/** 선택 수락, 다른 기기의 선점, 인계 메시지 소비를 실제 백엔드로 구분한다. */
public final class AttachSwitchHistory {
    static void must(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    static FakeSwitchEnv env(){
        FakeSwitchEnv e=new FakeSwitchEnv();
        DanpungPendingSwitch.useRuntime(e);DanpungPendingSwitch.useProbe(e);
        e.now=0;e.current=CP1;e.currentStatus=3;e.requested=AA1;
        DanpungPendingSwitch.selectionStart(e.service);
        DanpungPendingSwitch.selected(e.service,AA1,AA1.address);
        return e;
    }
    static void first(){
        // Eight independent taps model consecutive failed direct stops. The DiPO
        // suite exercises native 0x11/0x1c; this side consumes its actual status-4 contract.
        for(int i=0;i<8;i++){
            FakeSwitchEnv e=env();e.now=500;
            must(DanpungPendingSwitch.endNotReady(e.callback,CP1,4),"no first-tap reservation");
            must(e.queue.size()==1,"ambiguous reservation");
            Message m=e.popLast();e.now=1500;e.current=EMPTY;e.currentStatus=0;
            must(DanpungPendingSwitch.beforeMessage(e.handler,m),"selected target never delivered");
            must(AA1.messageText().equals(m.obj),"wrong OEM connect target");
            DanpungPendingSwitch.connectDelegated(e.service,AA1.type,AA1.address,AA1.serial,AA1.transfer);
            // Independent simulated GPM activation only after the actual OEM message named AA1.
            e.current=AA1;e.currentStatus=3;e.records.put(AA1.address,new int[]{3,1});
            DanpungPendingSwitch.status(e.callback,AA1,3);
            e.now+=6000;DanpungPendingSwitch.status(e.callback,CP1,4);
            must(e.queue.isEmpty() && e.sppCalls==0 && e.endCalls<=1,"late CP end reopened a session");
        }
    }
    static void late(){
        for(long when:new long[]{10_000,25_000,65_000}){
            for(boolean confirmed:new boolean[]{false,true}){
                FakeSwitchEnv e=env();e.now=400;
                must(DanpungPendingSwitch.endNotReady(e.callback,CP1,4),"reservation missing");
                Message old=e.popLast();e.now=800;
                // The user selects B before A's delayed message reaches the handler.
                e.requested=AA2;DanpungPendingSwitch.selectionStart(e.service);
                DanpungPendingSwitch.selected(e.service,AA2,AA2.address);
                e.current=confirmed?AA2:EMPTY;e.currentStatus=confirmed?3:0;
                if(confirmed)e.records.put(AA2.address,new int[]{3,1});
                DanpungPendingSwitch.status(e.callback,AA2,confirmed?3:4);
                int ends=e.endCalls,shows=e.aaShows,requests=e.sppCalls;
                e.now=when;
                must(!DanpungPendingSwitch.beforeMessage(e.handler,old),"old callback revived");
                must(e.endCalls==ends && e.aaShows==shows && e.sppCalls==requests,"stale callback side effects");
                must(e.current.same(confirmed?AA2:EMPTY) || !confirmed && e.current==EMPTY,"owner changed");
            }
        }
    }
    static void provider() throws Exception {
        FakeApRuntime rt=new FakeApRuntime();
        Object d=new Object();
        DanpungExistingAp.resetForTest();
        DanpungExistingAp.useStockHooksForTest(FakePpHelper.class.getName(),FakeDipoBridge.class.getName(),Object.class);
        ExistingApClient.installForTest(rt,4,null);DanpungExistingAp.attachDipo(d);
        FakeDipoBridge.reset();
        rt.now=1000;rt.discovery="1;8;10;1;0";ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(d);
        must(FakeDipoBridge.skipped==1 && FakeDipoBridge.started.isEmpty(),"pending selection lost");
        rt.now=2000;rt.setReady(10,2,2000,5000,5220,44);
        ApLease previous=ExistingApClient.current();must(previous!=null,"first lease missing");
        // A deferred callback and an old provider reply race a new epoch with the same generation.
        rt.now=2100;rt.discovery="1;0;11;2;5100";rt.next=previous;ExistingApClient.pollOnce();
        must(ExistingApClient.current()==null,"stale credential used");
        rt.now=2300;rt.setReady(11,2,2300,5300,5180,36);rt.drain();
        ApLease live=ExistingApClient.current();
        must(live!=null && live.epoch==11 && live.channel==36 && FakeDipoBridge.started.isEmpty(),"new lease lost");
        rt.now=5300;must(ExistingApClient.current()==null,"expired lease visible");
        rt.discovery="1;8;11;3;0";ExistingApClient.pollOnce();FakeDipoBridge.ensureHotspot(d);
        rt.now=5500;rt.discovery="1;1;11;4;0";ExistingApClient.pollOnce();rt.drain();
        must(FakeDipoBridge.started.equals(Arrays.asList(d)),"stock hotspot did not reopen exactly once");
    }
    public static void main(String[] a) throws Exception{
        if(a[0].equals("first"))first();else if(a[0].equals("late"))late();
        else if(a[0].equals("provider"))provider();else throw new AssertionError();
    }
}
