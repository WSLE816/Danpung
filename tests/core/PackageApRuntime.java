// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.io.*;
import java.util.*;
import kr.danpung.grt.ProviderCore;

/** 합성 RF 상태만 주입한다. 리스 송신·파싱·세대 확인은 양쪽의 제품 코드다. */
public final class PackageApRuntime implements ExistingApClient.Runtime,ProviderCore.Probe,ProviderCore.Clock {
    long time=10000;
    int builtin=ProviderCore.BUILTIN_YES;
    final List<Runnable> queue=new ArrayList<Runnable>();
    final ProviderCore core=new ProviderCore(this,this,99);
    final Object service=new Object();
    public long now(){return time;}
    public int builtin(){return builtin;}
    public ProviderCore.Sample ap(){
        return new ProviderCore.Sample(new ProviderCore.Candidate("rtwlan72","PackageExternal","SyntheticRadioKey",
            "02:00:00:00:00:07","10.9.8.1",24,5180,36,"101:1/102:2/103:3/5"));
    }
    public String discovery(){return core.snapshot().discovery();}
    public ApLease fetch(int role)throws Exception{
        if(role!=4)throw new AssertionError("wrong provider client");
        ByteArrayOutputStream wire=new ByteArrayOutputStream();
        ProviderCore.write(core.snapshot(),new DataOutputStream(wire));
        return ApLease.read(new ByteArrayInputStream(wire.toByteArray()),0,time);
    }
    public void post(Runnable r){queue.add(r);}
    public void cancel(){}
    public PackageApRuntime(){
        DanpungExistingAp.resetForTest();
        ExistingApClient.installForTest(this,4,null);
        DanpungExistingAp.attachDipo(service);step();
    }
    void step(){
        time+=1000;core.refresh();ExistingApClient.pollOnce();
        while(!queue.isEmpty())queue.remove(0).run();
    }
    public void external(){
        builtin=ProviderCore.BUILTIN_NO;
        for(int i=0;i<15 && ExistingApClient.current()==null;i++)step();
        if(ExistingApClient.current()==null)throw new AssertionError("no external lease");
    }
    public void builtinAgain(){
        builtin=ProviderCore.BUILTIN_YES;step();
        if(ExistingApClient.current()!=null || DanpungExistingAp.dipoOwn())throw new AssertionError("old lease retained");
    }
    public void close(){DanpungExistingAp.detach(service);}
}
