// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dtbt;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** DCore가 primary 인자로 기동한 프로세스만 순정 주 안내 메서드를 호출한다. */
final class PrimaryOutput {
    private final Object proxy;
    private final Method update;

    PrimaryOutput(Object proxy, Method update) {
        this.proxy = proxy;
        this.update = update;
    }

    static int send(PrimaryOutput output, ClusterProbe probe, int kind, byte[] payload) {
        if (kind != TbtFrame.TBT || !TbtFrame.sizeAllowed(kind, payload.length))
            return DTbtBinderMain.INVALID;
        ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        int type = b.getInt(), side = b.getInt();
        float direction = b.getFloat(), distance = b.getFloat();
        int distanceErr = b.getInt(), combiSide = b.getInt(), scale = b.getInt();
        int bar = b.getInt(), barErr = b.getInt();
        // V039/V040 NavigationCluster.updateTBTInfo가 값을 바꾸는 경우 원래 호출자에게 맡긴다.
        // bar=-1도 순정 구현에서는 bar=15, barErr=-2로 바뀐다. 실수는 양 끝을 포함한다.
        if (!(direction >= 0 && direction <= 360)
                || distanceErr < -3 || distanceErr > 0 || combiSide < 0 || combiSide > 4
                || !((scale >= 0 && scale <= 4) || scale == 15)
                || bar < 0 || bar > 100 || barErr < -2 || barErr > 0
                || type < 0 || type > 65535 || side < 0 || side > 65535
                || !(distance >= 0 && distance <= Float.MAX_VALUE))
            return DTbtBinderMain.INVALID;
        if (output == null || !probe.alive()) return DTbtBinderMain.UNAVAILABLE;
        try {
            // 순정 래퍼는 RemoteException을 삼킨다. 같은 서비스의 동기 호출 반환만 성공으로 본다.
            output.update.invoke(output.proxy, type, side, direction, distance, distanceErr,
                    combiSide, scale, bar, barErr);
            return DTbtBinderMain.OK;
        } catch (Exception uncertain) {
            return DTbtBinderMain.UNKNOWN;
        } catch (LinkageError uncertain) {
            return DTbtBinderMain.UNKNOWN;
        }
    }
}
