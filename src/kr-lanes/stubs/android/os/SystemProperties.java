package android.os;

/**
 * Compile-only declaration of the hidden KitKat framework methods used by the Danpung lane
 * helpers. Never packaged: compile-kr-lanes-helper.py puts it only on the javac/D8 classpath.
 * The target apps already call getInt/get from their own stock code; set(String,String) is the
 * same hidden KitKat method (stock DiPO sets sys.usb.vbus_ctrl with it).
 */
public class SystemProperties {
    public static int getInt(String key, int def) {
        throw new RuntimeException("stub");
    }

    public static String get(String key, String def) {
        throw new RuntimeException("stub");
    }

    public static void set(String key, String value) {
        throw new RuntimeException("stub");
    }
}
