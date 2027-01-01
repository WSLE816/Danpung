// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

/** The formatter may reuse space, never another callback's content. */
public final class NumericRecordTest {
    private static final int[] SEQ = { 99999999 };
    private static final int[] DATA = { 8, 3, 2 };

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void shapes() {
        int[] sequence = { 99999999 };
        for (int n : new int[] { 0, 2, 15, 247, 249, 256, 257 })
            check(WirelessPolicy.cpObservation(sequence,4,new int[n]) == null,
                    "accepted a malformed record");
        check(sequence[0] == 99999999, "rejection consumed a sequence");
        String first = WirelessPolicy.cpObservation(sequence,4,DATA);
        check("cpdiag v=1 seq=1 stage=4 items=8 matches=3 lanes=2".equals(first)
                && sequence[0] == 1, "wrap or layout");
        check(WirelessPolicy.line(35,-1,0,1) == null, "invalid status accepted");
        check("1;5;21474836480".equals(WirelessPolicy.line(35,5,5,0)), "split clock");
        check(Arrays.equals(DATA,new int[] {8,3,2}), "modified caller array");
        check(WirelessPolicy.cpObservation(null,4,DATA) == null &&
                WirelessPolicy.line(35,(int[]) null) == null, "missing input");
        // Write only the returned prefix. A rejected frame is untouched.
        int[] words = new int[256];
        Arrays.fill(words,-7);
        System.arraycopy(DATA,0,words,0,DATA.length);
        long length = WirelessPolicy.evaluate(55,4,3,0,words,99999999,0);
        check(length == first.length() && first.equals(new String(words,1,(int)length)), "numeric reply");
        for (int i=(int)length+1;i<words.length;i++) check(words[i]==-7,"overwrote tail");
        for (int op : new int[]{-1,6,17,36,70,903,929,Integer.MAX_VALUE}) {
            int[] before = words.clone();
            check(WirelessPolicy.evaluate(op,0,0,0,words,0,0)==-1 &&
                    Arrays.equals(words,before),"unexpected operation " + op);
        }
    }

    private static String repeated(char c, int n) {
        char[] data = new char[n];
        Arrays.fill(data, c);
        return new String(data);
    }

    private static void fieldWindows() throws Exception {
        // The old byte entry supplies an independent encoding oracle.
        for (int n : new int[] { 0, 1, 125, 126, 127, 128, 253, 254, 255, 256, 510, 511, 766 }) {
            for (String suffix : new String[] { "", "\0", "경보", "\ud83d\udce3", "\ud800", "\udc00" }) {
                String[] values = {repeated('x', n) + suffix, null, "", "10.0.5.1", "fe80::1%test"};
                java.io.ByteArrayOutputStream encoded = new java.io.ByteArrayOutputStream();
                java.io.DataOutputStream buf = new java.io.DataOutputStream(encoded);
                for (String value : values) {
                    byte[] bytes = value == null ? null : value.getBytes("UTF-8");
                    buf.writeShort(bytes == null ? -1 : bytes.length);
                    if (bytes != null) buf.write(bytes);
                }
                java.nio.ByteBuffer reply = WirelessPolicy.fields(443,0,0,0,values);
                byte[] wanted = WirelessPolicy.packet(443,0,0,0,encoded.toByteArray());
                check(wanted != null && reply != null && Arrays.equals(wanted,reply.array()), "field window");
            }
        }
        check(WirelessPolicy.fields(443,0,0,0,new String[512]) != null, "512 absent");
        check(WirelessPolicy.fields(443,0,0,0,new String[513]) == null, "513 absent");
        check(WirelessPolicy.fields(443,0,0,0,repeated('한',2730)) != null, "8192 bytes");
        check(WirelessPolicy.fields(443,0,0,0,repeated('한',2730)+"x") == null, "8193 bytes");
        check(WirelessPolicy.fields(443,0,0,0,repeated('x',8191)) == null, "prefix included");
        java.lang.reflect.Method packed=WirelessPolicy.class.getDeclaredMethod("nativeFields",
                Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, char[].class);
        packed.setAccessible(true);
        for (char[] malformed : new char[][] { {2, 'a'}, {3,'a','\ud800'}, new char[513], new char[8193] }) {
            check(packed.invoke(null,443,0,0,0,malformed)==null, "invalid field extent");
        }
        System.out.println("wireless text: split pairs, null, empty and byte limits passed");
    }

    public static void main(String[] args) throws Exception {
        shapes();
        fieldWindows();
        final CountDownLatch start = new CountDownLatch(1);
        java.util.List<FutureTask<Void>> tasks = new java.util.ArrayList<FutureTask<Void>>();
        for (int source=1;source<=4;source++) {
            final int marker=source;
            FutureTask<Void> task = new FutureTask<Void>(new java.util.concurrent.Callable<Void>() {
                public Void call() throws Exception {
                    start.await();
                    for (int i=0;i<512;i++) {
                        String line = WirelessPolicy.line(35,marker,0,i);
                        check(("1;"+marker+";"+i).equals(line),"mixed callbacks");
                        String sample = WirelessPolicy.cpObservation(SEQ,4,DATA);
                        check(sample.endsWith(" stage=4 items=8 matches=3 lanes=2"),"mixed record");
                    }
                    return null;
                }
            });
            tasks.add(task);
            new Thread(task).start();
        }
        start.countDown();
        for (FutureTask<Void> task : tasks) task.get();
        check(SEQ[0] == 2048,"lost sequence update");
        System.out.println("wireless numeric reports: closed op table, byte layout and 2048 pairs passed");
    }
}
