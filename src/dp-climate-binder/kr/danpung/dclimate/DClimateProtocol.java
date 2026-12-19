// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dclimate;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * S0 DCB1 v2. 와이어 ID와 OEM 트랜잭션 번호는 서로 다르다. HELLO의 abi_ok_mask는 u64이며 비트 i는
 * METHODS[i](MethodId 오름차순)다. 64개를 넘는 표는 허용하지 않는다(d-climate-wire MethodId::ALL과 1:1).
 */
final class DClimateProtocol {
    static final int HELLO = 1, CALL = 0x40, RET = 0x41, LSN = 0x42;
    static final int AA = 1, CP = 2;
    static final int OK = 0, LOCKED = 1, UNAVAILABLE = -1, BINDER = -3;
    static final int HEADER = 8, MAX_FRAME = HEADER + 2048;

    static final class Method {
        final int id, service, argc;
        final String name, signature;
        final char result;
        Method(int id, String name, String signature) {
            this.id = id;
            this.service = id >>> 8;
            this.name = name;
            this.signature = signature;
            this.argc = signature.indexOf(')') - 1;
            this.result = signature.charAt(signature.length() - 1);
        }
        boolean write() { return result == 'V'; }
    }

    // HELLO.abi_ok_mask의 비트 순서는 MethodId 오름차순이다.
    static final Method[] METHODS = {
        new Method(0x0101, "getTemperatureUnit", "()I"),
        new Method(0x0102, "getDriverOnlyValue", "()I"),
        new Method(0x0103, "getVRClimateStatus", "(I)F"),
        new Method(0x0104, "setVRClimateStatus", "(III)V"),
        new Method(0x0105, "setFrontClimateControl", "(II)V"),
        new Method(0x0106, "supportARearLockSettings", "()Z"),
        new Method(0x0107, "isNewTempRange", "()Z"),
        new Method(0x0108, "isSetAllDatcResp", "()Z"),
        new Method(0x0109, "getClimateInfo", "(I)I"),
        new Method(0x010a, "getClimateType", "()I"),
        new Method(0x010b, "isFrontMTCType", "()Z"),
        new Method(0x010c, "supportFrontClimateControl", "()Z"),
        new Method(0x0201, "getStrgWhlHeatingOpt", "()I"),
        // B-CAN 시트(캐스퍼 등 IUSMService 시트 미장착 차종): 사양·상태 인코딩은 USM과 같다.
        new Method(0x0202, "getDrvSeatHeatOption", "()I"),
        new Method(0x0203, "getAstSeatHeatOption", "()I"),
        new Method(0x0204, "getRLSeatHeatOption", "()I"),
        new Method(0x0205, "getRRSeatHeatOption", "()I"),
        new Method(0x0206, "getDrvSeatHeatState", "()I"),
        new Method(0x0207, "getAstSeatHeatState", "()I"),
        new Method(0x0208, "getRLSeatHeatState", "()I"),
        new Method(0x0209, "getRRSeatHeatState", "()I"),
        new Method(0x020a, "requestSeatHeaterVentInfo", "(IIII)V"),
        new Method(0x020b, "requestHeatingSeatProfileCmd", "(IIIIIIII)V"),
        new Method(0x0301, "getFrontSeatHeat_DrvState", "()I"),
        new Method(0x0302, "getFrontSeatHeat_AstState", "()I"),
        new Method(0x0303, "getRearSeatHeat_LeftState", "()I"),
        new Method(0x0304, "getRearSeatHeat_RightState", "()I"),
        new Method(0x0305, "getFrontSeatHeat_DrvOption", "()I"),
        new Method(0x0306, "getFrontSeatHeat_AstOption", "()I"),
        new Method(0x0307, "getRearSeatHeat_LeftOption", "()I"),
        new Method(0x0308, "getRearSeatHeat_RightOption", "()I"),
        new Method(0x0309, "setFrontSeatHeatDrvStep", "(I)V"),
        new Method(0x030a, "setFrontSeatHeatAstStep", "(I)V"),
        new Method(0x030b, "setRearSeatHeatLeftStep", "(I)V"),
        new Method(0x030c, "setRearSeatHeatRightStep", "(I)V"),
        new Method(0x0401, "getGearPStatus", "()I"),
        new Method(0x0402, "getVehicleSpeed", "()I"),
        new Method(0x0501, "isRearViewOn", "()Z"),
        new Method(0x0601, "isReverseStatus", "()Z"),
        new Method(0x0701, "getStatus", "()I"),
        new Method(0x0801, "set_RrDefogger_Cmd_AVN", "(I)V"),
        new Method(0x0802, "set_StrgWhlHeated_Cmd_AVN", "(I)V"),
        new Method(0x0803, "set_FLSeatHeatVRcmd_Cmd_AVN", "(I)V"),
        new Method(0x0804, "set_FRSeatHeatVRcmd_Cmd_AVN", "(I)V"),
        new Method(0x0805, "get_VR_SeatDrv_Option", "()I"),
        new Method(0x0806, "getVRStatus", "(I)I"),
    };

    static final class Call {
        final int id, role, index;
        final int[] args;
        Call(int id, int role, int index, int[] args) {
            this.id = id;
            this.role = role;
            this.index = index;
            this.args = args;
        }
    }

    static int methodIndex(int id) {
        for (int i = 0; i < METHODS.length; i++) if (METHODS[i].id == id) return i;
        return -1;
    }

    static ByteBuffer frame(int opcode, int size) {
        ByteBuffer b = ByteBuffer.allocate(HEADER + size).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte)'D').put((byte)'C').put((byte)'B').put((byte)'1');
        return b.put((byte)2).put((byte)opcode).putShort((short)size);
    }

    static Call call(byte[] packet, int length) {
        if (length != HEADER + 42 || packet.length < length) return null;
        ByteBuffer b = ByteBuffer.wrap(packet, 0, length).order(ByteOrder.LITTLE_ENDIAN);
        if (b.get() != 'D' || b.get() != 'C' || b.get() != 'B' || b.get() != '1'
                || b.get() != 2 || b.get() != CALL || b.getShort() != 42) return null;
        int id = b.getInt(), role = b.get(), service = b.get(), index = methodIndex(b.getShort() & 0xffff);
        if ((role != AA && role != CP) || index < 0) return null;
        Method method = METHODS[index];
        if (service != method.service || b.get() != (method.write() ? 1 : 0) || b.get() != method.argc)
            return null;
        int[] args = new int[method.argc];
        for (int i = 0; i < args.length; i++) args[i] = b.getInt();
        return new Call(id, role, index, args);
    }

    static byte[] hello(long abi, long services) {
        return frame(HELLO, 16).putLong(abi).putLong(services).array();
    }

    static byte[] result(int id, int status, int count, int value) {
        return frame(RET, 41).putInt(id).putInt(status).put((byte)count).putInt(value).array();
    }

    // Preserve the v2 framing, method table and ABI bit numbers. Only the
    // isNewTempRange response can carry V040's two optional booleans.
    static byte[] rangeResult(int id, int value, int extended, int evLoHi) {
        return frame(RET, 41).putInt(id).putInt(OK).put((byte)3)
                .putInt(value).putInt(extended).putInt(evLoHi).array();
    }

    static byte[] event(int kind, int[] values) {
        ByteBuffer b = frame(LSN, 36).put((byte)(kind >>> 8)).putShort((short)kind).put((byte)values.length);
        for (int value : values) b.putInt(value);
        return b.array();
    }

    private DClimateProtocol() {}
}
