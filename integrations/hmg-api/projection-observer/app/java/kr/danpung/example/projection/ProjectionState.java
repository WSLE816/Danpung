package kr.danpung.example.projection;

/** 화면이 열려 있는 동안 받은 통지로만 상태를 구성한다. */
final class ProjectionState {
    enum Link { UNKNOWN, CONNECTED, DISCONNECTED }
    enum Guidance { UNKNOWN, ACTIVE, INACTIVE, REROUTING }

    Link androidAuto = Link.UNKNOWN;
    Link carPlay = Link.UNKNOWN;
    Guidance guidance = Guidance.UNKNOWN;
    boolean carPlayWireless;

    boolean receive(String event, int value) {
        if (event == null) return false;
        switch (event) {
            case "aa_connected":
                if (androidAuto != Link.CONNECTED) guidance = Guidance.UNKNOWN;
                androidAuto = Link.CONNECTED;
                return true;
            case "aa_disconnected":
                androidAuto = Link.DISCONNECTED;
                guidance = Guidance.UNKNOWN;
                return true;
            case "cp_connected":
                carPlay = Link.CONNECTED;
                carPlayWireless = value == 1;
                return true;
            case "cp_disconnected":
                carPlay = Link.DISCONNECTED;
                carPlayWireless = false;
                return true;
            case "aa_guidance":
                if (androidAuto != Link.CONNECTED) return false;
                switch (value) {
                    case 1: guidance = Guidance.ACTIVE; return true;
                    case 2: guidance = Guidance.INACTIVE; return true;
                    case 3: guidance = Guidance.REROUTING; return true;
                    default: return false;
                }
            default:
                return false;
        }
    }
}
