package com.hkmc.cluster;

import android.content.Context;

public class NavigationCluster {
     
    public static class NaviTbtTrapInfo {
        public int fixedSpeed, mobileSpeed, overSpeedAlarm, redlineSpeed, nonSpeed, warningZone, curveWarning,
                mergeWarning, tollGateCurrency, tollGate, displayTG, barGraphLevel, speedLimit, busSpeed, speedLimitType,
                speedLimitUnit, speedInfoType, warningZone2, warningZone3, warningZone4, displayCountry, cameraSafetyAlert;

        public NaviTbtTrapInfo() {
            throw new RuntimeException("stub");
        }
    }

    public NavigationCluster(Context context) {
        throw new RuntimeException("stub");
    }

    public void updateLaneInfo(byte[] laneInfo) {
        throw new RuntimeException("stub");
    }

    public void updateTBTInfo(int displayType, int sideStreet, float direction, float distance, int distanceErr,
                              int combiSideStreet, int scale, int barGraphLevel, int barGraphLevelErr) {
        throw new RuntimeException("stub");
    }

    public void updateCluDataNew_14(int advancedTbtDisplay, int advancedTbtDirection, int advancedTbtDirection1,
                                    int patternGuideLane, int patternGuideColor) {
        throw new RuntimeException("stub");
    }

    public void updateCluData_14(int advancedTbtDisplay, int advancedTbtDirection, int advancedTbtDirection1) {
        throw new RuntimeException("stub");
    }

    public void updateRemainDis(int remainedDistance, int scaleUnit, int underDecimal, int nvDisplayTg) {
        throw new RuntimeException("stub");
    }

    public void updateTBTTrapInfoNew(NaviTbtTrapInfo info) {
        throw new RuntimeException("stub");
    }

    public void updateTBTSubInfo2C(int unit1, int fraction1, int integer1, int unit2, int fraction2, int integer2,
                                   int unit3, int fraction3, int integer3) {
        throw new RuntimeException("stub");
    }
}
