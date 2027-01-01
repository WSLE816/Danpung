// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * GpmNaviTBTManager with our rules, for whole orders of phone messages: main, HUD list and HUD distance in one step.
 * It keeps the two rules of the real sendHudList that hide a missing symbol: nothing below 0x40, no equal list twice.
 */
public final class HostGpmModel {
    static final long START = 100000;

    public HostCpStandardTest.FakeCluster mClusterService = new HostCpStandardTest.FakeCluster();
    private int mHudType = -1, mHudNext;
    private String mHudRoad, mRoad = "";
    private int mDisplayType, mEvent, mTurnSide, mDirection;
    private int distance = -1;
    /** The following step in the HUD list, as the ahead callback of the car stores it. */
    int ahead;
    /** The next main writes stay unconfirmed. */
    boolean refuse;
    /** GPM's own message queue has not run yet: turns and distances are stored but not drawn. */
    boolean queued;
    /** Road names that went to the cluster. */
    final List<String> names = new ArrayList<String>();
    int released;
    /** HUD lists written by GPM itself, without our 2 s repeats. */
    final List<byte[]> lists = new ArrayList<byte[]>();

    static HostGpmModel start(String policy) throws Exception {
        NavigationMessageTest.resetLive();
        SystemProperties.S.clear();
        SystemProperties.P.clear();
        SystemProperties.S.put(DanpungRoutePolicy.KEY, policy);
        SystemProperties.P.put(DanpungLog.KEY, 1);
        SystemProperties.P.put("sys.danpung.diag", 1);
        DanpungLog.reset();
        android.util.Log.LINES.clear();
        Handler.Q.clear();
        DanpungGuide.noHandler = false;
        HostRouteFilterTest.useSyntheticSpeed();
        SystemClock.T = START;
        DanpungNavBridge.navStatus(1);
        return new HostGpmModel();
    }

    /** Stock icons. A destination is 3, the number of the arrival picture. */
    static int icon(int event, int side) {
        switch (event) {
            case 3: return side == 2 ? 66 : 71;
            case 4: return side == 2 ? 67 : 70;
            case 8: return side == 2 ? 81 : 82;
            case 9: return side == 2 ? 173 : 174;
            case 19: return 3;
            default: return 65;
        }
    }

    public void onNextTurn(String road, int side, int event, int angle, int number) {
        if (!DanpungNavBridge.in(this, road, side, event, angle, number)
                || !DanpungTurn.onGpmTurn(this, road, side, event, angle, number) || event >= 0x20) return;
        mEvent = event;
        mTurnSide = side;
        mRoad = road;
        mDisplayType = icon(event, side);
        mDirection = event != 3 && event != 8 ? 0 : side == 2 ? 30 : 330;
        if (!queued) turn();
    }

    public void onNextTurnDistance(int value, int b, int unit) {
        if (!DanpungNavBridge.distance(this, value, b, unit) || !DanpungTurn.dist(this, value, b, unit)) return;
        distance = value;
        if (!queued) draw();
    }

    /** The queued message of a turn: the name of the road, then the main. */
    void turn() {
        if (DanpungNavBridge.mayDraw(this)) names.add(mRoad);
        draw();
    }

    /** The queued message of a distance, and the second half of a turn. */
    void draw() {
        if (!DanpungNavBridge.allowMain(this)) return;
        if (distance < 0 && mDisplayType < 0x40) mDisplayType = 2;
        int icon = mDisplayType, direction = mDirection, bar = distance < 0 ? 0xfe : 32, street = 65535;
        float shown = DanpungNavBridge.mainDistance(this, distance, 0);
        DanpungGuide.aaTbt(mClusterService, icon, shown, 0);
        int override = DanpungNavBridge.tunnelDistance(this, icon, direction, 0, distance < 0 ? -2 : 0);
        if (override >= 0) shown = override;
        int[] main = DanpungTurn.standard(icon, direction, shown, 0);
        if (main != null) { icon = main[0]; direction = main[1]; bar = main[2]; street = main[3]; }
        if (refuse) { DanpungNavBridge.unconfirmed(this); return; }
        mClusterService.updateTBTInfo(icon, street, direction, shown, 0, 0, 0, bar, 0);
        DanpungNavBridge.mainSent(this);
        sendHudList();
        int[] hud = DanpungNavBridge.hudDistance(this, distance, 0);
        if (distance >= 0) mClusterService.updateTBTSubInfo2C(0, 0, hud == null ? distance : hud[2], 0, 0, 0, 0, 0, 0);
    }

    private void sendHudList() {
        int type = DanpungTurn.hudIcon(mDisplayType, mEvent, mTurnSide, mDirection);
        if (type < 0x40) return;
        int next = DanpungNavBridge.nextIcon(this, ahead);
        if (mHudType == type && mHudNext == next && mRoad.equals(mHudRoad)) return;
        byte[] text = mRoad.getBytes(Charset.forName("UTF-16LE"));
        byte[] list = new byte[5 + text.length];
        list[0] = (byte) 0xf2;
        list[1] = (byte) (next == 0 ? 1 : 2);
        list[2] = (byte) type;
        list[3] = (byte) next;
        System.arraycopy(text, 0, list, 5, text.length);
        mClusterService.updateTPTurnListNew(list);
        lists.add(list);
        DanpungStandard.hudTurnAa(list);
        mHudType = type;
        mHudNext = next;
        mHudRoad = mRoad;
    }

    /** The release that GPM runs after navStatus(2). It can also come later or not at all. */
    void releaseGuidance() {
        if (DanpungNavBridge.deferRelease(this) || !DanpungNavBridge.canClear(this)) return;
        DanpungNavBridge.clear(this);
        for (int i = 0; i < 2; i++) mClusterService.updateTPTurnListNew(new byte[]{(byte) 0xf2, 0});
        mHudType = -1;
        distance = -1;
        released++;
        DanpungNavBridge.released(this);
    }

    /** The phone ends the route and GPM releases its guidance. */
    void end() {
        DanpungNavBridge.navStatus(2);
        releaseGuidance();
    }

    /** Time runs in 100 ms steps with our own timers: filter, arrival and the 2 s repeat of the HUD list. */
    void go(long at, int kmh) {
        while (SystemClock.T < START + at) {
            SystemClock.T = Math.min(START + at, SystemClock.T + 100);
            DanpungStandard.sample(kmh, SystemClock.T);
            for (Runnable task : new ArrayList<Runnable>(Handler.Q)) {
                if (task instanceof DanpungAaRoute || task instanceof DanpungApproach || task instanceof DanpungResend) {
                    Handler.Q.remove(task);
                    task.run();
                }
            }
        }
    }

    void state(byte[] message, String road, int side, int event) {
        NavigationMessageTest.bridgeCommit(this, DanpungNav.STATE_KIND, message);
        onNextTurn(road, side, event, -1, -1);
        finish(DanpungNav.STATE_KIND, message);
    }

    void position(byte[] message, int meters) {
        NavigationMessageTest.bridgeCommit(this, DanpungNav.POSITION_KIND, message);
        onNextTurnDistance(meters, meters, 1);
        finish(DanpungNav.POSITION_KIND, message);
    }

    private void finish(int kind, byte[] message) {
        DanpungNavBridge.in(this, "", kind, DanpungNav.END, message.length, NavigationMessageTest.crc(message));
    }

    /** All HUD lists the car got since the last call: symbol, or 0 for an empty list. */
    String symbols() {
        StringBuilder out = new StringBuilder();
        for (byte[] list : mClusterService.ahead) out.append(' ').append(list.length > 2 ? list[2] & 255 : 0);
        mClusterService.ahead.clear();
        return out.toString().trim();
    }

    /** The last main the car got: icon, direction and distance. */
    String main() {
        List<float[]> all = mClusterService.tbt;
        if (all.isEmpty()) return "none";
        float[] last = all.get(all.size() - 1);
        return (int) last[0] + "/" + (int) last[2] + "/" + (int) last[3];
    }
}
