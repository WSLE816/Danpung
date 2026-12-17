package android.os;

public class SystemClock {
    public static volatile long testElapsed = -1L;
    public static long elapsedRealtime() { return testElapsed >= 0 ? testElapsed : System.nanoTime() / 1000000L; }
    public static long uptimeMillis() { return elapsedRealtime(); }
}
