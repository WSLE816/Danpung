package android.util;

/** Host-test stand-in that records log lines. Test only. */
public class Log {
    public static final java.util.List<String> LINES = new java.util.ArrayList<String>();

    public static int i(String tag, String msg) { LINES.add("I/" + tag + ": " + msg); return 0; }
    public static int w(String tag, String msg) { LINES.add("W/" + tag + ": " + msg); return 0; }
}
