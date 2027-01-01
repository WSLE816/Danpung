// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.clupat2;

import java.io.DataOutputStream;

/** Serialise only the final NavigationCluster arguments for r0/r1 comparison. */
public final class PatternVectors {
    static DataOutputStream out = new DataOutputStream(System.out);
    private static void frame(Main.Call[] calls) throws Exception {
        out.writeByte(calls.length);
        for (Main.Call c : calls) {
            out.writeByte(c.kind);
            if (c.lane != null) out.write(c.lane);
            if (c.ints != null) for (int v : c.ints) out.writeInt(v);
            out.writeFloat(c.direction);
            out.writeFloat(c.distance);
        }
    }

    public static void main(String[] args) throws Exception {
        int n=0;
        byte[] list = Cases.list();
        StringBuilder expected=new StringBuilder("LIST ").append(list.length/3).append("\n");
        for (int i=0; i<list.length; i+=3) {
            expected.append((char)list[i]).append(" ").append(list[i]-'a'+1).append(" ")
                    .append(list[i+1]).append(" ").append(Cases.typeNames(list[i+2])).append("\n");
            int c = list[i], steps = list[i+1];
            out.writeByte(c);
            out.writeByte(steps);
            if (Cases.parseTypes(Cases.typeNames(list[i+2])) != list[i+2]) throw new AssertionError(c);
            for (int j=1; j<=steps; j++) { frame(Cases.step((char)c,j)); n++; }
            if (Cases.step((char)c,0) != null || Cases.step((char)c,steps+1) != null) throw new AssertionError(c);
        }
        if (!expected.toString().equals(Cases.listText())) throw new AssertionError("metadata");
        java.io.ByteArrayOutputStream log=new java.io.ByteArrayOutputStream();
        java.io.PrintStream text=new java.io.PrintStream(log);
        if(Main.run(new String[]{"list"},text)!=0||!expected.toString().equals(log.toString("UTF-8")))
            throw new AssertionError("list");
        for(String[] args2:new String[][]{{"clear","unknown"},{"step","a","999"},{"step","ab","1"},{"gate","x"},{}})
            if(Main.run(args2,text)!=2)throw new AssertionError("argv");
        log.reset();
        if(Main.run(new String[]{"gate"},text)!=4 || !log.toString("UTF-8").startsWith("GATE REFUSED reason="))
            throw new AssertionError("gear must deny "+log);
        log.reset();
        if(Main.run(new String[]{"step","a","1"},text)!=4
                || !log.toString("UTF-8").startsWith("STEP a 1 REFUSED reason="))
            throw new AssertionError("refused before bind "+log);
        // Model disappearing gear/service after binding, before the very first send.
        Main.Stats lost=new Main.Stats();
        Main.play(null, Cases.step('a',1),0,lost);
        if(lost.refused==null || lost.sends!=0 || lost.calls!=0 || lost.fail!=0)
            throw new AssertionError("unverified send after bind "+lost.calls);
        com.hkmc.micom.ISystemService.remaining=1;
        log.reset();
        if(Main.run(new String[]{"gate"},text)!=0 ||
           !"GATE ok reason=0 gear=1 gpm=-1 dipo=-1 cps=-1".equals(log.toString("UTF-8").trim()))
            throw new AssertionError("gate read "+log);
        // The first attempted Android call throws because the fixture has no
        // cluster. The second must be refused, even within the same burst.
        com.hkmc.micom.ISystemService.remaining=1;
        Main.Call frame = Cases.step('a',1)[0];
        Main.Stats edge = new Main.Stats();
        Main.play(null, new Main.Call[]{frame,frame}, 0, edge);
        if (edge.refused==null || edge.refused.reason()!=1 || edge.sends!=0 || edge.calls!=1 || edge.fail!=1)
            throw new AssertionError("gear changed in burst");
        log.reset();
        if (Main.run(new String[]{"clear","lane"},text)!=1 ||
                !log.toString("UTF-8").matches("CLEAR FAIL pid=[0-9]+ calls=0 ok=0 fail=1[\\r\\n]+"))
            throw new AssertionError("absent binder failure "+log);
        if (n != 99 || Cases.step('z',1) != null || Cases.clearSequence(64) != null) throw new AssertionError(n);
        for (String invalid : new String[]{"", "lane,", "sub,,lane", "unknown", "tbt, lane"})
            if (Cases.parseTypes(invalid) != -1) throw new AssertionError(invalid);
        if (new Gate(1,-1,0,-1).reason()!=0 || new Gate(0,0,0,0).reason()!=1 ||
                new Gate(1,3,4,1).reason()!=2 || new Gate(1,0,2,0).reason()!=3 ||
                new Gate(1,0,0,1).reason()!=3 || new Gate(0,3,2,-2).reason()!=4)
            throw new AssertionError("parking and projection guard");
        for (int mask=0; mask<64; ++mask) frame(Cases.clearSequence(mask));
        out.flush();
    }
}
