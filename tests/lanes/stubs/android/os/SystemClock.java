package android.os;

public class SystemClock {
    public static long T = 123456L;

    public static long elapsedRealtime() { return T; }
    public static long elapsedRealtimeNanos() { return T * 1000000L; }
    public static long uptimeMillis() { return T; }
}
