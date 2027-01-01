package kr.danpung.clupat2;

/** 정차 및 프로젝션 상태를 읽기 전용으로 확인한다. 이 프로필에서 P 신호값 1만 허용한다. 차종을 포팅할 때는 P와 다른 변속 위치의 값이 구분되는지 확인해야 한다. 상태를 읽는 데 실패하면 실행을 거부한다. */
final class Gate {
    static final int ABSENT = -1;
    static final int READ_ERROR = -2;

    static final int OK = 0;
    static final int UNREADABLE = 4;

    static final String DIPO = "android.dipo.IDiPOManager";

    final int gear;
    final int gpm;
    final int dipo;
    final int cps;

    Gate(int gear, int gpm, int dipo, int cps) {
        this.gear = gear;
        this.gpm = gpm;
        this.dipo = dipo;
        this.cps = cps;
    }

    static Gate read() {
        int gpm = value("gpm", "com.hkmc.gpm.IGpmInterfaces", "getGpmStatus");
        int dipo = value("dipo", DIPO, "getDiPOConnectStatus");
        int cps = value("dipo", DIPO, "getCurrentDiPOStat");
        return new Gate(value("com.hkmc.micom.system", "com.hkmc.micom.ISystemService", "getGearPStatus"),
                gpm, dipo, cps);
    }

    int reason() {
        int code = kr.danpung.usbexisting.WirelessPolicy.decide(700, gear, gpm, dipo, cps, 0, 0);
        return code < 0 ? UNREADABLE : code;
    }

    private static int value(String name, String iface, String method) {
        try {
            Class<?> binder = Class.forName("android.os.IBinder");
            Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
            if (b == null) {
                return ABSENT;
            }
            Object service = Class.forName(iface + "$Stub").getMethod("asInterface", binder).invoke(null, b);
            return ((Integer) Class.forName(iface).getMethod(method).invoke(service)).intValue();
        } catch (Throwable t) {
            return READ_ERROR;
        }
    }
}
