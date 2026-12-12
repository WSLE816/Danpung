package android.content;

/** Host-test stand-in: action, package, flags and int extras only. Test only. */
public class Intent {
    public final String action;
    public String pkg;
    public int flags;
    public final java.util.Map<String, Integer> extras = new java.util.LinkedHashMap<String, Integer>();

    public Intent(String action) {
        this.action = action;
    }

    public String getAction() { return action; }

    public Intent setPackage(String packageName) { pkg = packageName; return this; }

    public Intent addFlags(int f) { flags |= f; return this; }

    public Intent putExtra(String name, int value) { extras.put(name, value); return this; }

    public int getIntExtra(String name, int defaultValue) {
        Integer v = extras.get(name);
        return v == null ? defaultValue : v.intValue();
    }
}
