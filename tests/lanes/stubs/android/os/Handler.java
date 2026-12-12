package android.os;

/** Host-test stand-in: postDelayed only records; tests run Q by hand. Test only. */
public class Handler {
    public static final java.util.List<Runnable> Q = new java.util.ArrayList<Runnable>();

    public Handler(Looper looper) {
    }

    public boolean postDelayed(Runnable r, long delayMillis) {
        Q.add(r);
        return true;
    }

    public void removeCallbacks(Runnable r) {
        while (Q.remove(r)) {
        }
    }

    /** Runs and removes everything queued so far (not what the runs queue again). */
    public static void runAll() {
        java.util.List<Runnable> now = new java.util.ArrayList<Runnable>(Q);
        Q.clear();
        for (Runnable r : now) r.run();
    }
}
