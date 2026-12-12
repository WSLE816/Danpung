package kr.danpung.clupat2;

/** 정차 및 프로젝션 상태를 읽기 전용으로 확인한다. 이 프로필에서 P 신호값 1만 허용한다. 차종을 포팅할 때는 P와 다른 변속 위치의 값이 구분되는지 확인해야 한다. 상태를 읽는 데 실패하면 실행을 거부한다. */
final class Gate {
    static final int ABSENT = -1;
    static final int READ_ERROR = -2;

    static final int OK = 0;
    static final int NOT_PARKED = 1;
    static final int AA_ACTIVE = 2;
    static final int CP_ACTIVE = 3;
    static final int UNREADABLE = 4;

    static final int GPM_ATTACHED = 3;
    static final int DIPO_INITIALIZED = 2;
    static final int DIPO_ACTIVATED = 4;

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
        return new Gate(value("com.hkmc.micom.system", "com.hkmc.micom.ISystemService", "getGearPStatus"),
                value("gpm", "com.hkmc.gpm.IGpmInterfaces", "getGpmStatus"),
                value("dipo", DIPO, "getDiPOConnectStatus"),
                value("dipo", DIPO, "getCurrentDiPOStat"));
    }

    /** First refusal reason. A gear that does not read exactly 1 is never parked, ABSENT included. */
    int reason() {
        if (gear == READ_ERROR || gpm == READ_ERROR || dipo == READ_ERROR || cps == READ_ERROR) {
            return UNREADABLE;
        }
        if (gear != 1) {
            return NOT_PARKED;
        }
        if (gpm >= GPM_ATTACHED) {
            return AA_ACTIVE;
        }
        if ((dipo >= DIPO_INITIALIZED && dipo <= DIPO_ACTIVATED) || cps > 0) {
            return CP_ACTIVE;
        }
        return OK;
    }

    String values() {
        return "gear=" + gear + " gpm=" + gpm + " dipo=" + dipo + " cps=" + cps;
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
