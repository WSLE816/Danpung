package kr.danpung.cpc;

/** StartSession 대조 전용 최소 대역: 실제 DanpungClimate.prop과 같이 SystemProperties.get(key)를 읽는다. */
final class DanpungClimate {
    private DanpungClimate() { }

    static String prop(String key) {
        try {
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
            return v == null ? "" : (String) v;
        } catch (Throwable t) {
            return "";
        }
    }
}
