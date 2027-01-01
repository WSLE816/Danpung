// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.util.Arrays;
import kr.danpung.dnative.DAaBridge;

/** Real JNI, the usual COMMIT hook and an independent set of shape expectations. */
public final class HostNavShapeTest {
    private static final int STATE = DanpungNav.STATE_KIND, POSITION = DanpungNav.POSITION_KIND;
    private static int checks;
    private static long last;

    private static void expect(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    private static DanpungNav.Diagnostics deliver(int kind, byte[] data) {
        DanpungNav.endAll();
        Object receiver = new Object();
        int accepted = NavigationMessageTest.deliver(receiver, kind, data);
        DanpungNav.Diagnostics d = DanpungNav.diagnostics(receiver);
        expect(d != null && d.kind == kind && d.parseStatus == accepted
                && d.length == data.length && d.sequence > last
                && d.ticket == (d.sequence - 1) % 99999999 + 1, "message identity");
        last = d.sequence;
        return d;
    }

    private static void compare(int kind, byte[] data) {
        int[] w = DAaBridge.navShape(kind, data);
        DanpungNav.Diagnostics d = deliver(kind, data);
        expect(w != null && w.length >= 12, "JNI result");
        int[] observed=counts(d);
        expect(Arrays.equals(Arrays.copyOf(w,12),Arrays.copyOf(observed,12)), "native / delivered counters");
        int index=12;
        for (int i=0;i<w[10];i++,index++) expect(w[index]==observed[index], "step");
        for (int i=0;i<w[11];i++,index+=4) {
            expect(Arrays.equals(Arrays.copyOfRange(w,index,index+4),
                    Arrays.copyOfRange(observed,index,index+4)), "unknown tuple");
        }
        expect(w.length==index && Arrays.equals(w,observed), "no trailing data");
        int[] session=new int[128];
        d.copySession(session);
        expect(session[2]==w[3] && session[3]==w[5] && session[4]==w[10]
                && Arrays.equals(Arrays.copyOfRange(w,12,12+w[10]),
                Arrays.copyOfRange(session,64,64+w[10])), "session counts and per-step lanes");
    }
    private static int[] counts(DanpungNav.Diagnostics d) {
        int[] frame=new int[8+d.size()];
        expect(d.copyCounts(frame)==frame.length, "complete payload");
        return Arrays.copyOfRange(frame,8,frame.length);
    }

    private static void verifyDigest(int[] wire, int start, byte[] source) {
        try {
            byte[] sha = java.security.MessageDigest.getInstance("SHA-256").digest(source);
            for(int i=0; i<sha.length; ++i)
                expect((byte)(wire[start+i/4] >>> (24-8*(i%4))) == sha[i], "exact digest at "+start);
        } catch (java.security.NoSuchAlgorithmException failure) { throw new AssertionError(failure); }
    }

    private static void pulse() {
        for (int rich=0; rich<=1; rich++) for(int match=0; match<=1; match++)
        for(int gap=0; gap<=1; gap++) for(int beat=0; beat<=1; beat++)
        for(long at : new long[]{0L, 4294967280L, 79999999345678L})
        for(int age : new int[]{-1,0,1,5000,5001,15000,15001,15101,15201,600000}) {
            int[] f=new int[17];
            f[0]=(rich!=0 ? 65536 : 131072) | 4;
            f[3]=7; f[4]=-1; f[5]=beat==0?Integer.MIN_VALUE:12; f[6]=91;
            f[7]=gap; f[8]=match; f[9]=40; f[10]=40;
            for(int j=0;j<3;j++) {
                long stamp=at+100L*(j+1);
                f[11+2*j]=(int)stamp;
                f[12+2*j]=(int)(stamp>>>32);
            }
            long now=at+age;
            int reply=DAaBridge.projection(208,f,null,now,at);
            long since=gap!=0?at+100*(1+match):at;
            long dt=now-(rich==0?at+300:since);
            int expected=(rich!=0 && beat!=0?4:0) | ((dt<0 || dt>15000)?(rich!=0?1:2):0);
            expect(reply==expected && f[6]==91, "one inspection, same revision "+expected+"/"+reply);
            expect((((long)f[8]<<32)|(f[7]&0xffffffffL))==since,"guidance clock");
            expect(f[3]==(rich==0 || beat==0 ? 7 : now-since>5000 ? 8 : 0),"moving on real rich beat only");
        }
    }

    private static void stateImage() {
        byte[] raw={10,4,10,2,8,9};
        int[] v=DAaBridge.nativeNavigationImage(STATE,raw);
        expect(v!=null && v.length==54 && v[10]==2 && v[11]==10 && v[13]==18 &&
                v[38]==36 && v[49]==1 && v[50]==0 && v[51]==10 && v[53]==30,"packed step and packet digests");
        verifyDigest(v,22,raw);
        verifyDigest(v,30,"1true:9:false:-1:false:-1;-1:;0[]0[]".getBytes(java.nio.charset.Charset.forName("US-ASCII")));
        NavigationMessageTest.Wire packet=new NavigationMessageTest.Wire();
        for(int i=0; i<64; ++i) {
            if(i%4==0)packet.message(2,new NavigationMessageTest.Wire().text(1,"station"+i)
                    .message(2,new NavigationMessageTest.Wire().integer(2,1000+i).bytes()).bytes());
            packet.message(1,NavigationMessageTest.step(8, "test"+i));
        }
        v=DAaBridge.nativeNavigationImage(STATE,packet.bytes());
        expect(v!=null && v[v.length-5]==64 && v[v.length-4]==16,"maximum interleaved packet");
        int base=v[v.length-1]-8-16;
        verifyDigest(v,base+16,packet.bytes());
        for(int i=0;i<16;i++)
            expect(v[v[base+i]]==2 && v[v[base+i]+4]==1000+i*4,"separate stop index "+i);
    }

    private static void positionImage() {
        int[] v=DAaBridge.nativeNavigationImage(POSITION, NavigationMessageTest.position(75,39500));
        expect(Arrays.equals(v,new int[]{7,75,39500,1,75,85,0,39500,39500,345,0}),
                "separate turn, destination and arrival evidence");
        for(int count=0;count<=17;count++) {
            NavigationMessageTest.Wire packet=new NavigationMessageTest.Wire();
            byte[] display=new NavigationMessageTest.Wire().text(2,"0.7").integer(3,3).bytes();
            byte[] unknown=new NavigationMessageTest.Wire().integer(1,-1).text(2,"700").integer(3,1).bytes();
            for (int i=0;i<count;i++) {
                byte[] d=i==0 ? display : new NavigationMessageTest.Wire().integer(1,10*i).bytes();
                byte[] e=new NavigationMessageTest.Wire().message(1,d).text(2,"12:34").integer(3,(3L<<32)+i).bytes();
                packet.message(2,e);
            }
            packet.message(1,new NavigationMessageTest.Wire().message(1,unknown).integer(2,5).bytes());
            packet.message(3,new NavigationMessageTest.Wire().text(1,"ignored-road-label").bytes());
            v=DAaBridge.nativeNavigationImage(POSITION,packet.bytes());
            if(count>16) { expect(v==null,"reject 17 estimates"); continue; }
            expect(v!=null && v.length==8+3*count && v[0]==7 && v[1]==-1 && v[2]==-1
                    && v[4]==-1 && v[5]==5 && v[7]==(count==0?-1:-2),"raw unknown and destination source");
            for(int i=0;i<count;i++) {
                int at=8+3*i;
                expect(v[at]==(i==0?700:10*i) && v[at+1]==i && v[at+2]==3,"ordered estimates at "+i);
            }
        }
    }

    private static void positions() {
        // All combinations of up to three short top-level fields, including
        // duplicate semantic fields and lengths off by one in either direction.
        for (int size : new int[]{0, 1, 2, 3, 39, 40, 41, 61, 62, 63, 124, 125, 126, 127, 128}) {
            for (int pattern = 0; pattern < 27; pattern++) {
                NavigationMessageTest.Wire wire = new NavigationMessageTest.Wire();
                int n = pattern;
                for (int i = 0; i < 3; ++i) {
                    wire.message(1 + n % 3, new byte[size]); n /= 3;
                    byte[] bytes = wire.bytes();
                    compare(POSITION, bytes);
                    compare(POSITION, Arrays.copyOf(bytes, bytes.length - 1));
                    compare(POSITION, Arrays.copyOf(bytes, bytes.length + 1));
                }
            }
        }
        // Valid opaque envelope, malformed semantic distance.
        DanpungNav.Diagnostics d = deliver(POSITION, new byte[]{10, 1, 0});
        expect(counts(d)[0] == DanpungNav.DIAG_COMPLETE && d.parseStatus == DanpungNav.REJECTED,
                "envelope success cannot authorize a position");
    }

    private static void withoutShapeCounter(byte[] bytes, int expected) {
        DanpungNav.endAll();
        Object receiver = new Object();
        int crc = NavigationMessageTest.crc(bytes);
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        expect(DanpungNav.accept(receiver, "", STATE, DanpungNav.BEGIN, bytes.length, crc, 100) == DanpungNav.CONTROL,
                "transport loaded");
        expect(DanpungNav.accept(receiver, hex.toString(), STATE, DanpungNav.CHUNK, 0, crc, 101) == DanpungNav.CONTROL,
                "chunk accepted without shape counter");
        expect(DanpungNav.accept(receiver, "", STATE, DanpungNav.COMMIT, bytes.length, crc, 102) == expected,
                "semantic result is independent of the optional counter");
        DanpungNav.Diagnostics d = DanpungNav.diagnostics(receiver);
        expect(d != null && d.kind == STATE && d.length == bytes.length && d.sequence > last
                && d.parseStatus == expected && counts(d)[0] == DanpungNav.DIAG_UNAVAILABLE,
                "complete transport retains message identity without a shape counter");
        last = d.sequence;
    }

    public static void main(String[] args) {
        byte[] state = NavigationMessageTest.state(NavigationMessageTest.step(8, "fixture"));
        // The mandatory transport now handles BEGIN itself. No message has been committed yet.
        Object receiver = new Object();
        expect(DanpungNav.accept(receiver, "", STATE, DanpungNav.BEGIN, state.length,
                NavigationMessageTest.crc(state), 100) == DanpungNav.REJECTED, "missing transport rejects BEGIN");
        expect(NavigationMessageTest.deliver(receiver, STATE, state) == DanpungNav.REJECTED
                && DanpungNav.diagnostics(receiver) == null && DanpungNav.snapshot(receiver, 101) == null,
                "no fabricated diagnostic or guidance without the native receiver");
        expect(DAaBridge.navShape(STATE, state) == null, "no counters before load");
        System.load(args[0]);
        withoutShapeCounter(state, DanpungNav.STATE);
        withoutShapeCounter(new byte[]{10, 4, 0}, DanpungNav.REJECTED);
        expect(DAaBridge.nativeNavigationImage(123, state) == null
                && DAaBridge.nativeNavigationImage(STATE, null) == null
                && DAaBridge.nativeNavigationImage(STATE, new byte[16385]) == null,
                "semantic bounds");
        expect(DAaBridge.navShape(123, state) == null, "bad kind");
        expect(DAaBridge.navShape(STATE, null) == null, "null");
        expect(DAaBridge.navShape(STATE, new byte[16385]) == null, "too large");
        compare(STATE, state);
        compare(STATE, new byte[0]);
        compare(STATE, new byte[]{10, 8, 26, 6, 10, 4, 8, 5, 16, 1, 18, 2, 8, 26});
        compare(STATE, new byte[]{40, 5, 40, 8, 42, 0, 10, 2, 40, 7});
        pulse();
        stateImage();
        positionImage();
        positions();
        for (int length : new int[]{0, 1, 1023, 1024, 1025, 16383, 16384}) {
            byte[] body = new byte[length];
            for (int i = 0; i < length; i += 2) body[i] = 32;
            compare(STATE, body);
            compare(POSITION, body);
        }
        NavigationMessageTest.Wire wire = new NavigationMessageTest.Wire();
        for (int j = 0; j < 33; j++) wire.integer(99 + j, j);
        wire.integer(99, 8);
        DanpungNav.Diagnostics many = deliver(STATE, wire.bytes());
        int[] row=counts(many);
        expect(row[6]==1 && row[11]==32 && row[15+row[10]]==2 && row[4]==34,"distinct tag bound");
        wire = new NavigationMessageTest.Wire();
        for (int j = 0; j < 65; j++) wire.message(1, new byte[0]);
        many = deliver(STATE, wire.bytes());
        row=counts(many);
        expect(row[10]==64 && row[3]==65 && row[0]==DanpungNav.DIAG_LIMIT,
                "count the tag that hit the step limit");
        System.out.println(checks + " AA shape checks passed");
    }
}
