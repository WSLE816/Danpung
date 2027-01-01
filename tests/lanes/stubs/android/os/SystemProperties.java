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

    public static Runnable focusGate;
    public static int getInt(String key, int def) {
        if ("persist.danpung.nav.focus".equals(key) && focusGate != null) {
            Runnable change=focusGate;
            focusGate=null;
            change.run();
        }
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

    public static Runnable afterMain, afterArrival, afterGuide;
    public static void set(String key, String value) {
        sets++;
        if (!DENY.contains(key)) S.put(key, value);
        if (("sys.danpung.cp".equals(key) || "sys.danpung.aa".equals(key)) && afterGuide != null) {
            Runnable callback = afterGuide;
            afterGuide = null;
            callback.run();
        }
        if ("sys.danpung.main".equals(key) && afterMain!=null) {
            Runnable callback=afterMain;
            afterMain=null;
            callback.run();
        }
        if ("sys.danpung.arrive".equals(key) && afterArrival!=null) {
            Runnable callback=afterArrival;
            afterArrival=null;
            callback.run();
        }
    }
}
