// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 합성 OPACK/Bplist만 사용해 /info에서 승인한 111번 패널의 왕복을 검증한다. */
public final class UiSyncPanelHistory {
    static final String CLUSTER="Cluster_Display", CENTER="Center_Display";
    static void check(boolean value) {if (!value) throw new AssertionError();}
    static byte[] input(Object uuid,long type,long ssn,long psn) {
        return input(uuid,type,ssn,psn,null,false);
    }
    static byte[] input(Object uuid,long type,long ssn,long psn,Map<String,Object> command,boolean noAck) {
        Map<String,Object> h=new LinkedHashMap<String,Object>(),frame=new LinkedHashMap<String,Object>();
        h.put("type",type);h.put("ssn",ssn);h.put("psn",psn);h.put("version",2L);
        if (command!=null) h.put("data",Bplist.encode(command));
        if (noAck) h.put("noAck",Boolean.TRUE);
        if (uuid!=null) frame.put("displayUUID",uuid);
        frame.put("data",Bplist.encode(h));
        return OpackCodec.encode(frame);
    }
    static void replies(List<byte[]> v,int count,long ssn) {
        check(v.size()==count);
        for (byte[] row:v) {
            Object obj=OpackCodec.decode(row);check(obj instanceof Map);
            Map frame=(Map)obj;check(CLUSTER.equals(frame.get("displayUUID")));
            Map h=(Map)Bplist.decode((byte[])frame.get("data"));
            check(OpackCodec.asLong(h.get("ssn"))==ssn);
        }
    }
    static void begin(UiSync s) {
        replies(s.handle(input(CLUSTER,UiSync.RESET,0,1)),1,1);
        replies(s.handle(input(CLUSTER,UiSync.RESET_COMPLETE,1,2)),3,1);
        check(s.ready);
    }

    static void appearanceCommand(UiSync s, Object payload, boolean noAck) {
        long psn = s.lastRx + 1;
        Map<String,Object> cmd = new LinkedHashMap<String,Object>();
        cmd.put("type",19L);
        cmd.put("data",payload);
        List<byte[]> out = s.handle(input(CLUSTER,UiSync.COMMAND,s.session,psn,cmd,noAck));
        replies(out,noAck ? 0 : 1,s.session);
        check(s.ready && s.lastRx == psn);
        if (!noAck) {
            Map<?,?> frame = (Map<?,?>)OpackCodec.decode(out.get(0));
            Map<?,?> ack = (Map<?,?>)Bplist.decode((byte[])frame.get("data"));
            check(OpackCodec.asLong(ack.get("type")) == UiSync.COMMAND_ACK);
            check(OpackCodec.asLong(ack.get("asn")) == psn && !ack.containsKey("data"));
        }
    }

    static void phonePreferences(UiSync s) {
        Map<String,Object> data = new LinkedHashMap<String,Object>();
        data.put("uiAppearance",Boolean.FALSE);
        data.put("appearance",7L);
        data.put("mapAppearance",Boolean.TRUE);
        appearanceCommand(s,data,false);
        data.clear();
        data.put("appearance",9L);
        appearanceCommand(s,data,false);
        data.put("uiAppearance","private-test-value");
        data.put("mapAppearance",new LinkedHashMap<String,Object>());
        appearanceCommand(s,data,false);
        appearanceCommand(s,"private-test-value",false);
        data.put("uiAppearance",2.5);
        data.put("mapAppearance",10L);
        appearanceCommand(s,data,false);
        data.put("uiAppearance",1L);
        data.put("mapAppearance",0L);
        appearanceCommand(s,data,true);
    }

    public static void main(String[] args) throws Exception {
        System.load(System.getProperty("test.dcarplay"));
        check(CpAppearance.settingForPolicy(CpAppearance.POLICY_AUTO,null) == CpAppearance.SETTING_USER);
        check(CpAppearance.settingForPolicy(CpAppearance.POLICY_LIGHT,null) == CpAppearance.SETTING_USER);
        check(CpAppearance.settingForPolicy(CpAppearance.POLICY_DARK,null) == CpAppearance.SETTING_USER);
        for (int policy = 0; policy <= 2; policy++) {
            for (int setting = 0; setting <= 2; setting++)
                check(CpAppearance.settingForPolicy(policy, Integer.toString(setting)) == setting);
        }
        UiSync s=new UiSync();s.reopen();begin(s);
        for (int i=3;i<=617;i++) {
            replies(s.handle(input(CLUSTER,UiSync.COMMAND,s.session,i)),1,s.session);
            check(s.lastRx==i);
        }
        // The count matches the upstream observation, the bytes are generated here.
        for (Object foreign:new Object[]{CENTER,null,Long.valueOf(2),"unknown"}) {
            for (long t:new long[]{UiSync.RESET,UiSync.COMMAND,UiSync.RESET_COMPLETE,UiSync.COMMAND_ACK}) {
                long tx=s.nextTx,rx=s.lastRx,ssn=s.session;
                List<byte[]> out=s.handle(input(foreign,t,ssn,999));
                check(out.isEmpty() && s.ready && s.session==ssn && s.nextTx==tx && s.lastRx==rx);
                check(CLUSTER.equals(s.panel.get("displayUUID")));
            }
        }
        replies(s.handle(input(CLUSTER,UiSync.COMMAND,1,618)),1,1);
        s.reopen();check(s.handle(input(CENTER,UiSync.RESET,0,1)).isEmpty() && s.session==0);
        begin(s);
        if (args.length == 1 && "wrap-seq".equals(args[0])) {
            java.lang.reflect.Field seq = UiSync.class.getDeclaredField("diagSeq");
            seq.setAccessible(true);
            seq.setLong(s,Integer.MAX_VALUE - 1L);
        }
        phonePreferences(s);
        System.out.println("617 synthetic cluster envelopes, 16 foreign inputs, resumed command and fresh handshake passed");
    }
}
