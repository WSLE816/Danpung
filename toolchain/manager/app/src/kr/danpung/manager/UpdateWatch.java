// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.io.IOException;
import java.net.Socket;

/** 작업 하나의 취소와 진행 표시. cancel()은 화면 스레드에서 불러도 된다. UpdateHttp가 이 객체를 잠그고 응답이나 취소를 기다린다. */
class UpdateWatch {
    private boolean cancelled;
    private Socket live;

    /** 받은 바이트 수. total은 모르면 0. 작업 스레드에서 불린다. */
    void progress(long done, long total) {}

    /** TCP 소켓을 닫아 기다리던 읽기를 바로 끝낸다. TLS 종료 인사를 보내지 않아 화면 스레드의 통신 금지에 걸리지 않는다. */
    final synchronized void cancel() {
        cancelled = true;
        cut(live);
        notifyAll();
    }

    final synchronized boolean cancelled() { return cancelled; }

    final void check() throws UpdateFailure {
        if (cancelled()) throw new UpdateFailure("cancelled");
    }

    /** 취소할 때 닫을 소켓을 정한다. */
    final synchronized void attach(Socket socket) { live = socket; }

    /** 요청 하나가 쓰던 소켓을 닫는다. 뒤이은 요청의 소켓은 건드리지 않는다. */
    final synchronized void cut(Socket socket) {
        if (live == socket) live = null;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
            // 이미 닫힌 소켓이다.
        }
    }
}
