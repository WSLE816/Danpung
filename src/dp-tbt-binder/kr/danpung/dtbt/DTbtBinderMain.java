// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dtbt;

import java.io.DataInputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.CRC32;

/**
 * DCore 전용 DTB1. 기본 모드는 검증만 하며 primary 모드는 주 안내 한 종류만 전송한다.
 * 동기 서비스 호출의 성공 응답으로 화면 표시를 확인할 수는 없다.
 */
public final class DTbtBinderMain {
    static final int OK = 0, INVALID = 1, UNAVAILABLE = 2, UNKNOWN = 3, ALL = 63;
    private static final int PRIMARY = 0x100;
    private static final int HEADER = 16, MAGIC = 0x31425444; // DTB1, little endian

    private DTbtBinderMain() { }

    public static void main(String[] args) {
        boolean primary = args.length == 1 && "primary".equals(args[0]);
        if (args.length != 0 && !primary) { System.exit(2); return; }
        FileInputStream input = new FileInputStream(FileDescriptor.in);
        FileOutputStream output = new FileOutputStream(FileDescriptor.out);
        System.setOut(System.err);
        int code = 1;
        try {
            serve(input, output, ClusterProbe.discover(), primary);
            code = 0;
        } catch (IOException broken) {
            // 잘린 요청이나 끊긴 소켓은 감독자가 처리한다. 입력값을 로깅하지 않는다.
        } finally {
            try { input.close(); } catch (IOException ignored) { }
            try { output.close(); } catch (IOException ignored) { }
        }
        System.exit(code);
    }

    private static void reply(OutputStream out, int kind, int status, int seq, int caps, byte[] payload)
            throws IOException {
        int bytes = payload == null ? 0 : 4;
        ByteBuffer response = ByteBuffer.allocate(HEADER + bytes).order(ByteOrder.LITTLE_ENDIAN);
        response.putInt(MAGIC).put((byte) kind).put((byte) status).putShort((short) bytes)
                .putInt(seq).putInt(caps);
        if (payload != null) {
            CRC32 crc = new CRC32();
            crc.update(payload);
            response.putInt((int) crc.getValue());
        }
        out.write(response.array());
        out.flush();
    }

    // 읽을 요청이 없으면 소켓에서 잠든다. 별도 재시도, 타이머, Binder 구독을 두지 않는다.
    static void serve(InputStream input, OutputStream out, ClusterProbe probe) throws IOException {
        serve(input, out, probe, false);
    }

    static void serve(InputStream input, OutputStream out, ClusterProbe probe, boolean primary) throws IOException {
        int caps = probe.capabilities();
        PrimaryOutput writer = primary && caps == ALL ? probe.bindPrimary() : null;
        if (writer != null) caps |= PRIMARY;
        boolean ready = primary ? writer != null : caps == ALL;
        reply(out, 0, ready ? OK : UNAVAILABLE, 0, caps, null);
        DataInputStream in = new DataInputStream(input);
        byte[] header = new byte[HEADER];
        int expected = 1;
        for (;;) {
            int first = in.read();
            if (first < 0) return;
            header[0] = (byte) first;
            in.readFully(header, 1, HEADER - 1);
            ByteBuffer head = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            if (head.getInt() != MAGIC) throw new IOException("DTB1 magic");
            int kind = head.get() & 255, flags = head.get() & 255;
            int size = head.getShort() & 65535, seq = head.getInt();
            if (flags != 0 || seq == 0 || head.getInt() != 0 || !TbtFrame.sizeAllowed(kind, size))
                throw new IOException("DTB1 request");
            if (primary && seq != expected) throw new IOException("DTB1 sequence");
            byte[] payload = new byte[size];
            in.readFully(payload);
            if (primary) {
                expected = seq == -1 ? 1 : seq + 1;
                int status = PrimaryOutput.send(writer, probe, kind, payload);
                reply(out, 0x80 | kind, status, seq, caps, payload);
                if (status == UNKNOWN) return;
                continue;
            }
            boolean valid = TbtFrame.validate(kind, payload);
            int needed = kind == TbtFrame.AA ? ALL : 1 << (kind - 1);
            int status = !valid ? INVALID
                    : (caps & needed) == needed && probe.alive() ? OK : UNAVAILABLE;
            reply(out, 0x80 | kind, status, seq, caps, payload);
        }
    }
}
