package kr.danpung.usbexisting;

final class SppPreconditionModel {
    private SppPreconditionModel() { }
    static int[] predict(int count, int slot, int hfp, int hfpk, int apple, int busy) {
        if (count < 0 || slot < 0 || hfp < 0 || hfpk < 0) return new int[] { 0, 0, -1, -1 };
        boolean listed = slot > 0, present = hfp > 0;
        int path, pre;
        int disconnect = busy < 0 ? -1 : busy == 1 ? 0 : 1; // btcmOnlyHfpDisconnect is false while BTCM is busy
        if (count == 2) {
            if (present) {
                if (listed) { if (hfpk == 0) { path = 1; pre = disconnect; } else { path = 2; pre = 0; } }
                else { path = 3; pre = -1; } // btcmDisconnect(hfp): return not modelled
            } else {
                if (listed) { path = 4; pre = 0; } else { path = 5; pre = -1; }
            }
        } else {
            if (hfpk == 0 && present) { path = 6; pre = disconnect; } else { path = 7; pre = 0; }
        }
        int branch, pret;
        if (apple < 0) { branch = 0; pret = -1; }
        else if (apple == 1) { branch = 1; pret = -1; } // A: direct RFCOMM open, return not modelled
        else if (present) {
            if (hfp == 1) { branch = 2; pret = 0; } // B: the target holds HFP, no side effect
            else if (pre == 1) { branch = 3; pret = 1; }
            else if (pre == 0) { branch = 5; pret = 0; }
            else { branch = 0; pret = -1; }
        } else {
            if (pre == 1) { branch = 3; pret = 1; }
            else if (pre == 0) { branch = 4; pret = hfpk != 0 ? 0 : -1; } // D: btcmOnlyHfpConnect needs HFP state 0
            else { branch = 0; pret = -1; }
        }
        return new int[] { path, branch, pre, pret };
    }
}
