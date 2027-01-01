// SPDX-License-Identifier: GPL-3.0-or-later
package com.ev6.cpwl;

import static com.ev6.cpwl.OwnerRegressionSuite.*;
import android.os.SystemProperties;
import com.hkmc.userprofile.UserProfileManager;
import java.net.URL;
import java.net.URLClassLoader;
import java.io.File;

/** OEM 승인 화면의 결과는 등록 DB에서 공급한다. 허용·예약·실제 SPP 부착을 각각 검사한다. */
public final class OwnerAttachHistory {
    static void choose() {
        DanpungProjectionOwner.actions.connectPP(1,A,IDA,1);
        check(!DanpungProjectionOwner.allowAuto(A),"approval not yet delivered");
    }
    static void ready() {
        int n=Bridge.sppAttachedCount;
        choose();drain();
        check(Bridge.sppAttachedCount==n+1 && A.equals(Bridge.sppUps.get(Bridge.sppUps.size()-1)),
              "only the selected peer's live SPP attached");
    }
    static void acl(){
        reset(true);DanpungProjectionOwner.aaStatusOverride=6;
        Bridge.sBtcm.sppUp.add(A);Bridge.sBtcm.sppUp.add(B);
        check(!DanpungProjectionOwner.allowAuto(A) && Bridge.sppUps.isEmpty(),"unselected Android stole CP");
        DanpungProjectionOwner.actions.connectPP(1,B,IDB,1);
        check(!DanpungProjectionOwner.allowAuto(A) && !DanpungProjectionOwner.allowAuto(B),"preapproval");
        drain();check(Bridge.sppAttachedCount==1 && Bridge.sppUps.size()==1 && B.equals(Bridge.sppUps.get(0)),
                      "Android ACL displaced explicit iPhone");
        publishSession(B,IDB);check(countEvent("B/0=3")==1 && countEvent("A/0=3")==0,"wrong peer published");
    }
    static void registrations() {
        for (int outcome=0;outcome<4;outcome++) {
            for (boolean empty : new boolean[]{false,true}) {
                reset(true);DanpungProjectionOwner.aaStatusOverride=6;
                pp.rows.clear();if(!empty) pp.putRow(B,IDB,0,true);
                Bridge.sBtcm.sppUp.add(A);
                check(!DanpungProjectionOwner.allowAuto(A),"unselected during AA");
                if(outcome==0) {
                    pp.putRow(A,IDA,0,true);ready();
                } else {
                    // Refused registration leaves no DB row. A cancelled or expired request
                    // cannot authorize a later autonomous retry, even if its DB row appears.
                    if(outcome==2)pp.putRow(A,IDA,0,true);
                    choose();
                    if(outcome==2)DanpungProjectionOwner.actions.cancelConnectionPP(1,A,IDA,1);
                    if(outcome==3)DanpungProjectionOwner.testMonoNs+=60_000_000_000L;
                    drain();
                    check(Bridge.sppAttachedCount==0,"failed/cancelled/expired registration attached");
                    advance(61000);check(!DanpungProjectionOwner.allowAuto(A),"retired registration authorized");
                    pp.putRow(A,IDA,0,true);ready();
                }
                check(Bridge.sppAttachedCount==1,"exactly one accepted");
                check(Bridge.sppUps.size()==1 && A.equals(Bridge.sppUps.get(0)),"other phone attached");
            }
        }
    }
    static void restarts() {
        reset(true);
        check(DanpungProjectionOwner.allowAuto(A),"paired stock auto selection at boot");
        DanpungProjectionOwner.aaStatusOverride=6;
        Bridge.sBtcm.sppUp.add(A);ready();publishSession(A,IDA);
        check(countEvent("A/0=3")==1,"first publish");
        DanpungProjectionOwner.finalized(cp,1);dipo.active=false;DanpungProjectionOwner.status(cp,0);
        drain();advance(60000);
        check(Bridge.sppAttachedCount==1 && !DanpungProjectionOwner.allowAuto(A),"old selection retained");
        ready();publishSession(A,IDA);
        check(countEvent("A/0=3")==2,"second request did not complete");
        // A head-unit process restart discards its owner and pending callbacks while the
        // PPP registration and phone SPP state survive. Whole restart clears both sides.
        for(boolean phoneStillUp:new boolean[]{true,false}) {
            reset(true);
            DanpungProjectionOwner.aaStatusOverride=6;
            if(phoneStillUp)Bridge.sBtcm.sppUp.add(A);
            check(owner().pendingAttempt==null && owner().explicitConnect==null && Bridge.scheduled.isEmpty(),
                  "old in-flight state after process restart");
            choose();drain();
            if(phoneStillUp)check(Bridge.sppAttachedCount==1,"retained SPP was not used");
            else {
                check(Bridge.sppAttachedCount==0 && Bridge.scheduled.size()==1,"restart must establish SPP");
                Bridge.sBtcm.sppUp.add(A);Bridge.onSppUp(A);
                check(Bridge.sppAttachedCount==1,"new SPP did not attach");
            }
            publishSession(A,IDA);check(countEvent("A/0=3")==1,"fresh publish");
        }
    }
    public static final class PhoneCalls implements com.tcc.iap2.IIap2Service {
        boolean reachable;int calls,updates;
        public boolean Iap2SvcNowPlayingStart(){return reachable;}
        public boolean Iap2SvcTelephonyStartCallState(){calls++;return reachable;}
        public boolean Iap2SvcTelephonyStartUpdates(){updates++;return reachable;}
    }
    static void handoff() {
        for(boolean keep:new boolean[]{false,true})for(int path=0;path<4;path++){
            reset(true);SystemProperties.set("persist.danpung.cp.keepbt",keep?"1":"0");
            PhoneCalls phone=new PhoneCalls();Bridge.sIap2=phone;Bridge.sAddr=A;
            Bridge.sBtcm.sppUp.add(A);DanpungProjectionOwner.bootstrap(A);
            Object token=DanpungProjectionOwner.queueToken();
            DanpungProjectionOwner.onSppUpAttached();
            check(DanpungProjectionOwner.keepSessionOnComp4Disconnect(),"late old comp4 event not isolated");
            DanpungProjectionOwner.onIap2Connected(4);
            check(Bridge.sSession,"comp4 SPP attached");
            if(path==2){
                Bridge.sSession=false;Bridge.sBtcm.sppUp.clear();
                check(DanpungProjectionOwner.onSppDownDetach(A),"real loss before CP handoff ignored");
                advance(60000);check(pp.status3Calls==0 && phone.calls==0,"false wireless publication");
                continue;
            }
            check(DanpungProjectionOwner.allowQueued(A,token,5),"same peer's comp5 denied");
            Bridge.sCpClient=true;Bridge.sCpWireless=true;
            DanpungProjectionOwner.onIap2Connected(5);
            phone.reachable=path!=1;
            publishSession(A,IDA);
            check(!DanpungProjectionOwner.BtRetention.keep(),"wrong active BT policy");
            Bridge.sBtcm.sppUp.clear();DanpungProjectionOwner.onSppDownDetach(A);
            advance(500);advance(500);advance(500);
            check(countEvent("A/0=3")==1 && countEvent("A/0=4")==0,"BT-only callback ended control");
            check(phone.calls==(path==1?3:1) && phone.updates==phone.calls,"subscription retry budget");
            if(path==1) {
                DanpungProjectionOwner.finalized(cp,1);dipo.active=false;DanpungProjectionOwner.status(cp,0);drain();
                check(countEvent("A/0=4")==1,"final control failure did not end A");
            } else if(path==3){
                DanpungProjectionOwner.finalized(cp,1);dipo.active=false;DanpungProjectionOwner.status(cp,0);drain();
                Bridge.sCpClient=false;Bridge.sCpWireless=false;Bridge.sSession=false;Bridge.sAddr=B;
                Bridge.sBtcm.sppUp.add(B);
                DanpungProjectionOwner.actions.connectPP(1,B,IDB,1);drain();
                DanpungProjectionOwner.bootstrap(B);
                check(DanpungProjectionOwner.queueToken()!=token,"second selection did not acquire a queue token");
                check(!DanpungProjectionOwner.allowQueued(A,token,5),"old comp5 passed into B");
            } else check(owner().status3Confirmed()&&!owner().has(DanpungProjectionOwner.FINALIZED),"handoff closed active peer");
        }
    }
    static void usb() {
        reset(true);DanpungProjectionOwner.aaStatusOverride=6;
        Bridge.sBtcm.sppUp.add(A);ready();publishSession(A,IDA);
        check(DanpungProjectionOwner.skipWirelessUsbReset(),"wireless connection would reset USB");
        Object prev=DanpungProjectionOwner.queueToken();
        // The AP provider owns a Wi-Fi dongle. Only a confirmed wired phone changes DiPO's USB session.
        check(!owner().has(DanpungProjectionOwner.WIRED) && countEvent("A/0=3")==1,"Wi-Fi dongle identified as phone");
        Bridge.sUsb=true;DanpungProjectionOwner.created(cp);DanpungProjectionOwner.started(cp,0);
        long wireGen=(owner().has(DanpungProjectionOwner.WIRE_EPOCH)?owner().generation:-1L);
        check(owner().has(DanpungProjectionOwner.WIRED) && !DanpungProjectionOwner.skipWirelessUsbReset(),"wired start suppressed");
        check(!DanpungProjectionOwner.allowQueued(A,prev,5),"wired start resurrected wireless work");
        DanpungProjectionOwner.finalized(cp,0);Bridge.sUsb=false;dipo.active=false;DanpungProjectionOwner.status(cp,0);drain();
        Bridge.sUsb=true;DanpungProjectionOwner.created(cp);DanpungProjectionOwner.started(cp,0);
        check((owner().has(DanpungProjectionOwner.WIRE_EPOCH)?owner().generation:-1L)>wireGen && owner().has(DanpungProjectionOwner.WIRED) && !owner().has(DanpungProjectionOwner.FINALIZED),"second wired attach");
        check(!DanpungProjectionOwner.skipWirelessUsbReset(),"wired reset replaced with wireless path");
        dipo.active=true;DanpungProjectionOwner.status(cp,1);drain();
        DanpungProjectionOwner.actions.disconnectPP(1,"","danpung-wired-cp",0);drain();
        check(cp.disconnects==1,"wired stop callback count");
    }
    static void newProfile(String classes,String work,final String wireless)throws Exception {
        reset(true);DanpungProjectionOwner.aaStatusOverride=6;
        DanpungProjectionOwner.actions.connectPP(1,A,IDA,1);
        Object old=DanpungProjectionOwner.queueToken();
        android.content.Context ctx=new android.content.Context();ctx.dipoService=dipo;
        // The default V039 path delegates an AA deletion to the stock handler.
        check(!com.android.settings2.bluetooth.DanpungProjectionDelete.maybeDelete(ctx,
            new com.android.settings2.bluetooth.aW(),A),"stock AA deletion intercepted");
        pp.rows.clear();
        android.bluetooth.BluetoothAdapter.instance.getRemoteDevice(A).bondState=10;
        UserProfileManager.type=1;drain();
        check(!DanpungProjectionOwner.allowQueued(A,old,4) && Bridge.sppAttachedCount==0,"deleted A attached");
        Bridge.sBtcm.sppUp.add(B);
        DanpungProjectionOwner.actions.connectPP(1,B,IDB,1);
        check(!DanpungProjectionOwner.allowAuto(B),"approval bypass");drain();
        check(pp.status3Calls==0 && Bridge.sppAttachedCount==0,"unregistered new phone attached");
        // Approval only affects the current user's registration.
        pp.putRow(B,IDB,1,true);
        DanpungProjectionOwner.actions.connectPP(1,B,IDB,1);DanpungProjectionOwner.allowAuto(B);drain();
        check(Bridge.sppAttachedCount==1 && Bridge.sppUps.get(0).equals(B),"B not attached");
        publishSession(B,IDB);
        check(pp.events.size()==1 && countEvent("B/1=3")==1 && !DanpungProjectionOwner.allowQueued(A,old,5),
              "wrong profile/peer published");
        // Keep the whole sequence in one JVM. Isolate the real Theme classes from
        // the owner's Android-service fixture, as they are isolated in the host tests.
        // DiPO and iAP2 run in different processes. HotSpot cannot register one
        // absolute library path with two class loaders. Each needs its own copy.
        check(kr.danpung.usbexisting.WirelessPolicy.available(),"DiPO wireless JNI");
        try(URLClassLoader backend=new URLClassLoader(new URL[]{new File(classes).toURI().toURL()},null){
            @Override protected String findLibrary(String name) {
                return "DWireless".equals(name) ? wireless : super.findLibrary(name);
            }
        }){
            Class<?> policy=Class.forName("kr.danpung.usbexisting.WirelessPolicy",true,backend);
            check(policy.getClassLoader()==backend && Boolean.TRUE.equals(policy.getMethod("available").invoke(null)),
                  "iAP2 wireless JNI");
            Class.forName("kr.danpung.cpc.AttachHistory",true,backend).getMethod("main",String[].class)
                .invoke(null,(Object)new String[]{"start",work});
        }
    }
    public static void main(String[] args)throws Exception {
        if(args[0].equals("registration"))registrations();
        else if(args[0].equals("restart"))restarts();
        else if(args[0].equals("handoff"))handoff();
        else if(args[0].equals("usb"))usb();
        else if(args[0].equals("cross-acl"))acl();
        else if(args[0].equals("profile"))newProfile(args[1],args[2],args[3]);
        else throw new AssertionError();
    }
}
