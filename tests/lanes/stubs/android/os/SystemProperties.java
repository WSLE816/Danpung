package android.os;

/** Host-test stand-in for the hidden KitKat SystemProperties (settable maps). Test only. */
public class SystemProperties {
    public static final java.util.Map<String, Integer> P = new java.util.HashMap<String, Integer>();
    /** String values (get/set); getInt parses them when P has no entry. */
    public static final java.util.Map<String, String> S = new java.util.HashMap<String, String>();
    /** Keys whose set() is silently ignored (models a denied uid-1000 write). */
    public static final java.util.Set<String> DENY = new java.util.HashSet<String>();
    public static int sets;
    /** Models a failing property read. */
    public static boolean THROW;

    public static int getInt(String key, int def) {
        if (THROW) throw new IllegalStateException("synthetic property failure");
        Integer value = P.get(key);
        if (value != null) return value.intValue();
        String s = S.get(key);
        if (s == null || s.trim().length() == 0) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public static String get(String key, String def) {
        Integer value = P.get(key);
        if (value != null) return String.valueOf(value);
        String s = S.get(key);
        return s == null ? def : s;
    }

    public static void set(String key, String value) {
        sets++;
        if (!DENY.contains(key)) S.put(key, value);
    }
}
