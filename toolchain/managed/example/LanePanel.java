package sample.dashboard;

import kr.danpung.DanpungLegacyLanes;

/** PC에서 차종 화면에 전달되는 차로 개수를 확인하는 합성 표시기. */
public final class LanePanel {
    public static void main(String[] args) {
        DanpungLegacyLanes.Result lanes = DanpungLegacyLanes.parse(args[0]);
        LaneOutput.show(lanes.present ? lanes.laneCount : 0);
    }
}
