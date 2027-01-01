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

/**
 * DCore 전용 DTB1. 기본 모드는 검증만 하며 primary 모드는 주 안내 한 종류만 전송한다.
 * 동기 서비스 호출의 성공 응답으로 화면 표시를 확인할 수는 없다.
 */
public final class DTbtBinderMain {
    static final int OK = 0, INVALID = 1, UNAVAILABLE = 2, UNKNOWN = 3, ALL = 63;
    private static final int PRIMARY = 0x100;
    // Local facts for Rust. Only a completed PrimaryOutput call returns wire status here.
    private static final int CHECK_HELLO = 4, WRITE_HELLO = 5, ALIVE = 6, DEAD = 7;
    private static final int HEADER = 16;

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
        out.write(TbtFrame.reply(kind,status,seq,caps,payload));
        out.flush();
    }

    // 읽을 요청이 없으면 소켓에서 잠든다. 별도 재시도, 타이머, Binder 구독을 두지 않는다.
    static void serve(InputStream input, OutputStream out, ClusterProbe probe) throws IOException {
        serve(input, out, probe, false);
    }

    static void serve(InputStream input, OutputStream out, ClusterProbe probe, boolean primary) throws IOException {
        if (TbtFrame.required(TbtFrame.TBT,36) != 1) {
            // Refuse startup before binding to the stock writer.
            out.write(new byte[] {'D','T','B','1',0,2,0,0,0,0,0,0,0,0,0,0});
            out.flush();
            throw new IOException("DTB1 unavailable");
        }
        int caps = probe.capabilities();
        PrimaryOutput writer = primary && caps == ALL ? probe.bindPrimary() : null;
        if (writer != null) caps |= PRIMARY;
        reply(out, 0, primary ? WRITE_HELLO : CHECK_HELLO, 0, caps, null);
        DataInputStream in = new DataInputStream(input);
        byte[] header = new byte[HEADER];
        int expected = primary ? 1 : 0;
        for (;;) {
            int first = in.read();
            if (first < 0) return;
            header[0] = (byte) first;
            in.readFully(header, 1, HEADER - 1);
            ByteBuffer head = TbtFrame.header(header,expected);
            int kind = head.getInt(), size = head.getInt(), seq = head.getInt();
            expected = head.getInt();
            byte[] payload = new byte[size];
            in.readFully(payload);
            int observed = primary ? PrimaryOutput.send(writer, probe, kind, payload)
                    : probe.alive() ? ALIVE : DEAD;
            reply(out, kind, observed, seq, caps, payload);
            if (observed == UNKNOWN) return;
        }
    }
}
