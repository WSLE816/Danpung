// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dtbt;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** DTB1 모의 송신용 값 검사와 순정 API 인수 순서. Sink는 호스트 대역만 사용한다. */
final class TbtFrame {
    static final int TBT = 1, LANE = 2, REMAIN = 3, CLU14 = 4, TRAP = 5, TURNS = 6, AA = 7;

    private TbtFrame() { }

    interface Sink {
        void turn(int a, int b, float direction, float distance, int c, int d, int e, int f, int g);
        void lanes(byte[] frame);
        void remain(int a, int b, int c, int d);
        void junction(int a, int b, int c, int d, int e);
        void trap(int[] fields);
        void turns(byte[] frame);
    }

    static boolean sizeAllowed(int kind, int bytes) {
        switch (kind) {
            case TBT: return bytes == 36;
            case LANE: return bytes == 81;
            case REMAIN: return bytes == 16;
            case CLU14: return bytes == 20;
            case TRAP: return bytes == 88;
            case TURNS: return bytes >= 2 && bytes <= 4096;
            case AA: return bytes == 96;
            default: return false;
        }
    }

    static boolean validate(int kind, byte[] payload) {
        return map(kind, payload, null);
    }

    static boolean map(int kind, byte[] payload, Sink sink) {
        if (!sizeAllowed(kind, payload.length)) return false;
        ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        switch (kind) {
            case TBT:
                float direction = b.getFloat(8), distance = b.getFloat(12);
                if (Float.isNaN(direction) || Float.isInfinite(direction)
                        || Float.isNaN(distance) || Float.isInfinite(distance)) return false;
                if (sink != null) sink.turn(b.getInt(0), b.getInt(4), direction, distance, b.getInt(16),
                        b.getInt(20), b.getInt(24), b.getInt(28), b.getInt(32));
                return true;
            case LANE:
                if ((payload[0] & 255) != 0xf1) return false;
                if (sink != null) sink.lanes(payload.clone());
                return true;
            case REMAIN:
                if (sink != null) sink.remain(b.getInt(), b.getInt(), b.getInt(), b.getInt());
                return true;
            case CLU14:
                if (sink != null) sink.junction(b.getInt(), b.getInt(), b.getInt(), b.getInt(), b.getInt());
                return true;
            case TRAP:
                if (sink != null) {
                    int[] fields = new int[ClusterProbe.TRAP_FIELDS.length];
                    b.asIntBuffer().get(fields);
                    sink.trap(fields);
                }
                return true;
            case TURNS:
                if ((payload[0] & 255) != 0xf2 || (payload.length == 2 && payload[1] != 0)) return false;
                if (sink != null) sink.turns(payload.clone());
                return true;
            case AA: return summary(b);
            default: return false;
        }
    }

    // 0x8006은 회전과 차선, 0x8007은 거리만 전달한다. 단위 미상은 그대로 보존한다.
    private static boolean summary(ByteBuffer b) {
        int kind = b.getInt(), count = b.getInt(), primary = b.getInt(), turn = b.getInt();
        int laneStep = b.getInt(), lanes = b.getInt(), meters = b.getInt(), unit = b.getInt();
        if (kind == 0x8006) {
            if (count < 0 || count > 64 || primary < -1 || primary >= count || meters != -1 || unit != -1)
                return false;
            if (primary < 0 ? turn != -1 : !((turn >= 3 && turn <= 29) || (turn >= 32 && turn <= 50)))
                return false;
            if (laneStep < -1 || laneStep >= count || lanes < -1 || lanes > 16
                    || (laneStep < 0) != (lanes == 0)) return false;
        } else if (kind == 0x8007) {
            if (count != -1 || primary != -1 || turn != -1 || laneStep != -1 || lanes != -1
                    || meters < -1 || unit < -1) return false;
        } else return false;
        for (int i = 0; i < 16; ++i) {
            int lane = b.getInt();
            if ((i >= lanes && lane != 0) || (lane & ~0x3ffff) != 0
                    || ((lane >>> 9) & ~lane) != 0) return false;
        }
        return true;
    }
}
