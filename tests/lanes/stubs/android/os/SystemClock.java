package android.os;

public class SystemClock {
    public static long T = 123456L;

    public static long elapsedRealtime() { return T; }
    public static long uptimeMillis() { return T; }
}
