package android.os;

/** Host-test stand-in. Test only. */
public class Looper {
    public static Looper getMainLooper() { return new Looper(); }
}
