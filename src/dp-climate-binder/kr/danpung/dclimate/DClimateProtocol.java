// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dclimate;

import java.util.Arrays;

/**
 * S0 DCB1 v2. 와이어 ID와 OEM 트랜잭션 번호는 서로 다르다. HELLO의 abi_ok_mask는 u64이며 비트 i는
 * METHODS[i](MethodId 오름차순)다. 64개를 넘는 표는 허용하지 않는다(d-climate-wire MethodId::ALL과 1:1).
 */
final class DClimateProtocol {
    static final int HELLO = 1, CALL = 0x40, RET = 0x41, LSN = 0x42;
    static final int AA = 1, CP = 2;
    static final int OK = 0, LOCKED = 1, UNAVAILABLE = -1, BINDER = -3;
    static final int HEADER = 8, MAX_FRAME = HEADER + 2048;

    static final class Method {
        final int id, service, argc;
        final String name, signature;
        final char result;
        Method(int id, String name, String signature) {
            this.id = id;
            this.service = id >>> 8;
            this.name = name;
            this.signature = signature;
            this.argc = signature.indexOf(')') - 1;
            this.result = signature.charAt(signature.length() - 1);
        }
        boolean write() { return result == 'V'; }
    }

    // The JVM resolves these descriptors against the car. Rust owns the
    // wire order, operations, IDs and signatures in MethodId::ALL.
    static final Method[] METHODS = catalog();

    private static Method[] catalog() {
        bind();
        int n = (int)nativeExchange(11,-1,null,null,0,0);
        if (n <= 0 || n > 64) throw new LinkageError("DCB1 catalog");
        Method[] result = new Method[n];
        byte[] row = new byte[80];
        java.nio.charset.Charset ascii = java.nio.charset.Charset.forName("US-ASCII");
        for (int i = 0; i < n; i++) {
            int key = (int)nativeExchange(11,i,null,row,0,0);
            int split = (key >>> 8) & 255;
            if (key <= 0 || methodIndex(key >>> 16) != i) throw new LinkageError("DCB1 ordinal");
            result[i] = new Method(key >>> 16, new String(row,0,split,ascii), new String(row,split,key & 255,ascii));
        }
        return result;
    }

    static final class Call {
        final int id, role, index;
        final int[] args;
        Call(int id, int role, int index, int[] args) {
            this.id = id;
            this.role = role;
            this.index = index;
            this.args = args;
        }
    }

    static int methodIndex(int id) { return (int)nativeExchange(12,id,null,null,0,0); }
    static int callback(int code, int[] events, int service) {
        return (int)nativeExchange(13,code,events,null,service,0);
    }
    static int words(int kind, int available) { return (int)nativeExchange(14,kind,null,null,available,0); }
    static int arrayLength(int length) { return (int)nativeExchange(15,length,null,null,0,0); }

    static int evDispatch(int operation, int[] fresh, long started, long now) {
        return (int)nativeExchange(18, operation, fresh, null, started, now);
    }
    static long retry(int failures) { return nativeExchange(17,failures,null,null,0,0); }
    static int schedule(int phase, int[] words, long now, int idle) {
        int plan = (int)nativeExchange(16,phase,words,null,now,idle);
        if (plan < 0) throw new IllegalStateException("DCB1 clock");
        return plan;
    }

    private static final long BUILD_HASH = 0x4d2bb3b452011e03L;
    private static volatile boolean bound;

    // The standalone process has no dependency on the projection apps.
    // bind() resolves the native catalogue once, before any service transaction.
    private static native long nativeExchange(int op, int code, int[] words, byte[] packet, long x, long y);

    static synchronized void bind() {
        if (bound) return;
        if ("Dalvik".equals(System.getProperty("java.vm.name"))) System.load("/system/lib/libDWireless.so");
        else System.loadLibrary("DWireless");
        if (nativeExchange(0,0,null,null,0,0)!=BUILD_HASH) throw new LinkageError("DCB1 contract");
        bound = true;
    }

    static int listenerCount(int service) {
        return (int)nativeExchange(19, service, null, null, 0, 0);
    }

    static boolean listenerMatches(int service, byte[] declarations) {
        return declarations != null && nativeExchange(19, service, null, declarations, 0, 0) == 1;
    }

    static boolean callHeader(byte[] packet) {
        return nativeExchange(1,0,null,packet,0,0)==1;
    }

    static Call call(byte[] packet, int length) {
        int[] row = new int[12];
        long id = nativeExchange(2,length,row,packet,0,0);
        if (id<0 || row[2]<0 || row[2]>=METHODS.length) return null;
        Method m = METHODS[row[2]];
        if (m.id!=id || m.argc!=row[3]) return null;
        return new Call(row[0],row[1],row[2],Arrays.copyOfRange(row,4,4+m.argc));
    }

    private static byte[] write(int op,int length,int type,int[] words,long x,long y) {
        byte[] bytes = new byte[length];
        if (nativeExchange(op,type,words,bytes,x,y)!=length) throw new IllegalArgumentException("DCB1 frame");
        return bytes;
    }

    static byte[] hello(long abi, long services) {
        return write(3,24,0,null,abi,services);
    }

    static byte[] result(int id, int status, int count, int value) {
        return write(4,49,count,new int[]{value},id,status);
    }

    static byte[] rangeResult(int id, int value, int extended, int evLoHi) {
        return write(4,49,3,new int[]{value,extended,evLoHi},id,OK);
    }

    static byte[] event(int kind, int[] values) {
        return write(5,44,kind,values,0,0);
    }

    static long operations(int method, int[] args) {
        return nativeExchange(6,method,args,null,0,0);
    }

    static int gate(int phase,int role,int[] observations,long operations) {
        return (int)nativeExchange(phase,role,observations,null,operations,0);
    }

    static int heatingAttempt(int attempt, int[] observed, long elapsed) {
        return (int)nativeExchange(9, attempt, observed, null, elapsed, 0);
    }

    static int[] fillHeating(int[] observed, int[] sample) {
        int[] updated = observed == null ? new int[] {-1, -1} : observed.clone();
        return nativeExchange(10, 0, updated, null, sample[0], sample[1]) == 1 ? updated : null;
    }

    private DClimateProtocol() {}
}
