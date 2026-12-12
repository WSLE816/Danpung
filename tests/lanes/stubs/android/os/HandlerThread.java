package android.os;

/** Host-test stand-in: never runs a thread; start only counts. Test only. */
public class HandlerThread {
    public static int STARTS;
    public final String name;

    public HandlerThread(String name) {
        this.name = name;
    }

    public void start() { STARTS++; }

    public Looper getLooper() { return new Looper(); }
}
