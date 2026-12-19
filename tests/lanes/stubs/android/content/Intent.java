package android.content;

/** Host-test stand-in: action, package, flags and primitive extras. Test only. */
public class Intent {
    public final String action;
    public String pkg;
    public int flags;
    public final java.util.Map<String, Integer> extras = new java.util.LinkedHashMap<String, Integer>();
    private final java.util.Map<String, Boolean> booleans = new java.util.LinkedHashMap<String, Boolean>();

    private final java.util.Map<String, Object> fields = new java.util.LinkedHashMap<String, Object>();

    public Intent putExtra(String key, String value) { fields.put(key, value); return this; }
    public String getStringExtra(String key) { return (String) fields.get(key); }
    public Intent putExtra(String key, long value) { fields.put(key, value); return this; }
    public long getLongExtra(String key, long fallback) {
        return fields.containsKey(key) ? (Long) fields.get(key) : fallback;
    }

    public Intent(String action) {
        this.action = action;
    }

    public String getAction() { return action; }

    public Intent setPackage(String packageName) { pkg = packageName; return this; }

    public Intent addFlags(int f) { flags |= f; return this; }

    public Intent putExtra(String name, int value) { extras.put(name, value); return this; }

    public Intent putExtra(String name, boolean value) { booleans.put(name, value); return this; }

    public boolean getBooleanExtra(String name, boolean defaultValue) {
        Boolean v = booleans.get(name);
        return v == null ? defaultValue : v.booleanValue();
    }

    public int getIntExtra(String name, int defaultValue) {
        Integer v = extras.get(name);
        return v == null ? defaultValue : v.intValue();
    }
}
