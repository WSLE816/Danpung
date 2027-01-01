// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

/** JNI access shared by the phone and the receiver of OEM lane frames. */
public final class DLanesCodec {
    private DLanesCodec() { }

    public static String observation(int[] sequence,byte[] frame,int gate) {
        byte[] row = new byte[96];
        synchronized(sequence) {
            int op=gate==1?11:gate==0?10:9;
            int n=DLanesBridge.laneData(op,sequence[0],frame==null?new byte[0]:frame,row);
            if(n<=0 || row[0]<=0 || row[0]>=row.length)return null;
            String line=new String(row,1,row[0],java.nio.charset.Charset.forName("US-ASCII"));
            sequence[0]=n;
            return line;
        }
    }

    public static String describe(int op, byte[] frame) {
        if (frame == null) return op == 5 ? "null" : "len=0";
        byte[] row = new byte[op == 5 ? 515 : op == 6 ? 2048 : 128];
        int n = DLanesBridge.laneData(op, 0, frame, row);
        return n > 0 ? new String(row, 0, n, java.nio.charset.Charset.forName("US-ASCII")) : "";
    }

    /** A fresh carrier for a single Binder write, never reused by the timer. */
    public static byte[] arrivalFrame(int symbol) {
        byte[] frame = new byte[5];
        int used = DLanesBridge.laneData(12,symbol,null,frame);
        if (used == frame.length) return frame;
        return used == 2 ? java.util.Arrays.copyOf(frame,used) : null;
    }

    public static int legacy(byte[] text, byte[] output) {
        return DLanesBridge.laneData(4, 0, text, output);
    }
}
