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
        if (!TbtFrame.accepts(kind, payload, 1))
            return DTbtBinderMain.INVALID;
        ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        int type = b.getInt(), side = b.getInt();
        float direction = b.getFloat(), distance = b.getFloat();
        int distanceErr = b.getInt(), combiSide = b.getInt(), scale = b.getInt();
        int bar = b.getInt(), barErr = b.getInt();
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
