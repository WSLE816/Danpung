package kr.danpung.dnative;

/** JVM callers of the same JNI frame commands exercised by the ARM fixture. */
public final class DLanesProbe {
    private DLanesProbe() {}
    private static final int ENCODE=1, RECOLOUR=2, HINT=3, JUNCTION=6, EXITS=7;

    // Private contract with d-lanes/lanes/junction.rs.
    public static final int PAIRED = 1, ALLOW_THROUGH = 4, ALLOW_TURN = 8, EARLY = 32;
    public static final int UNRELIABLE = -1, NO_MATCH = 0, THROUGH = 1, TURN = 2;

    public static boolean encodeLane(byte[] frame, int laneIndex, int laneCount, int packed, int hint) {
        return DLanesBridge.frame(ENCODE,frame,null,null,laneIndex,laneCount,packed,hint)==1;
    }

    public static int recolourFrame(byte[] src, int family, int dim, boolean highlight, byte[] out) {
        return DLanesBridge.frame(RECOLOUR,src,out,null,family,dim,highlight?1:0,0);
    }

    public static int cpExitScores(int[] set) {
        return set==null ? 0 : DLanesBridge.frame(EXITS,null,null,set,0,0,0,0);
    }

    public static int[] cpLaneBuffer() {
        return "on".equals(DLanesBridge.state()) ? new int[18] : null;
    }

    /** A JNI failure after a frame has started invalidates this frame. */
    public static byte[] renderJunction(byte[] layout, int choice) {
        if (layout==null || layout.length<67 || choice<1 || choice>5) return null;
        byte[] out=layout.clone();
        return DLanesBridge.frame(JUNCTION,out,null,null,choice,0,0,0)==1 ? out : null;
    }

    public static int aaStepHint(int type, int side, int angle) {
        return DLanesBridge.frame(HINT,null,null,null,type,side,angle,0);
    }

    /** 실패한 화면의 일부를 호출자에게 내보내지 않는다. */
    public static int focusMeters(int kmh) {
        return Math.max(0, DLanesBridge.guidance(7, new int[]{kmh}, 0, 0));
    }

    public static int trapBar(int meters, int scale) {
        return Math.max(0, DLanesBridge.guidance(7, new int[]{meters,scale,1}, 0, 0));
    }

    public static int cpFam(byte[] frame) {
        int facts = DLanesBridge.laneData(3,0,frame,null);
        return facts < 0 ? 0 : facts & 255;
    }
}
