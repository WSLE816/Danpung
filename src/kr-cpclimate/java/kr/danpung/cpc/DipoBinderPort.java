// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import android.os.IBinder;
import android.os.SystemClock;

/**
 * 기존 호스트 회귀 시험이 모의 전송과 모의 OEM 리스너를 주입하는 호환 클래스.
 * 실기 DCB1은 DCore가 스폰한 DClimateBinder의 상속 파일 기술자에서만 처리한다.
 */
abstract class DipoBinderPort extends Thread {
    private static final int DETACH_TRIES = 30;
    final DipoOem oem;
    final DipoListeners.Slot[] listeners;
    private volatile boolean stopped;
    private volatile boolean detachOnExit;

    DipoBinderPort(DipoOem oem, DipoListeners.Slot[] listeners) {
        super("danpung-dcb1");
        this.oem = oem;
        this.listeners = listeners;
        setDaemon(true);
    }

    int open() { return -1; }
    int send(int fd, byte[] frame, int timeout) { return -1; }
    int recv(int fd, byte[] frame, int timeout) { return -1; }
    void close(int fd) {}
    boolean authorized() { return false; }
    void revoked() {}

    void shutdown() {
        stopped = true;
        interrupt();
        DanpungClimate.awaitWorker(this);
    }

    /** 레일 폐쇄: join 없이 멈추고, 끝나는 이 스레드가 OEM 리스너를 해제한다. */
    void stopAndDetach() {
        detachOnExit = true;
        stopped = true;
        interrupt();
        // 시작 전이거나 이미 끝난 작업자만 호출 스레드에서 한 번 해제한다(DiPO 주 스레드를 재우지 않는다).
        if (!isAlive()) detachListeners();
    }

    boolean detachListeners() {
        boolean complete = true;
        for (DipoListeners.Slot slot : listeners) {
            if (slot != null && !slot.detachAll()) complete = false;
        }
        return complete;
    }

    private void detachUntilDone() {
        for (int i = 0; i < DETACH_TRIES && !detachListeners(); i++) {
            try { Thread.sleep(1000); } catch (InterruptedException wake) { /* 해제는 계속 시도한다. */ }
        }
    }

    private boolean refreshListeners() {
        boolean changed = false;
        for (DipoListeners.Slot slot : listeners) {
            try {
                IBinder b = oem.service(slot.service);
                changed |= slot.attach(b != null && b.isBinderAlive() ? b : null);
            } catch (Exception unavailable) { /* 다음 서비스 확인 때 다시 조회한다. */ }
        }
        return changed;
    }

    boolean send(int fd, byte[] frame) {
        return send(fd, frame, 600) == frame.length;
    }

    private boolean events(int fd, byte[][][] sent) {
        for (int s = 0; s < listeners.length; s++) {
            byte[][] latest = listeners[s].snapshot();
            for (int i = 0; i < latest.length; i++) {
                if (latest[i] != null && (sent[s] == null || latest[i] != sent[s][i])
                        && !send(fd, latest[i])) return false;
            }
            sent[s] = latest;
        }
        return true;
    }

    /** 레일이 닫혔으면 연결을 끊고 끝낸다. */
    private boolean closed() {
        if (authorized()) return false;
        stopped = true;
        detachOnExit = true;
        revoked();
        return true;
    }

    private boolean serve(int fd, long caps, long helloDeadline) {
        int remaining = (int)(helloDeadline - SystemClock.elapsedRealtime());
        byte[] hello = DcbProtocol.hello(oem.abi, caps);
        if (remaining <= 0 || send(fd, hello, remaining) != hello.length) return false;
        byte[][][] sent = new byte[listeners.length][][];
        byte[] buffer = new byte[DcbProtocol.MAX_FRAME];
        long refreshAt = SystemClock.elapsedRealtime() + 1000;
        boolean exchanged = false;
        while (!stopped && !isInterrupted()) {
            if (!events(fd, sent)) break;
            int n = recv(fd, buffer, 100);
            if (n < 0 || stopped) break;
            if (n > 0) {
                DcbProtocol.Call call = DcbProtocol.call(buffer, n);
                if (call != null && DcbProtocol.METHODS[call.index].write() && closed()) break;
                if (call == null || !send(fd, oem.execute(call))) break;
                exchanged = true;
            }
            if (SystemClock.elapsedRealtime() >= refreshAt) {
                if (closed()) break;
                // 서비스가 교체되면 새 HELLO 뒤에 현재 서비스의 이벤트 묶음을 다시 전송한다.
                if (refreshListeners() || caps != oem.serviceCaps()) break;
                refreshAt = SystemClock.elapsedRealtime() + 1000;
            }
        }
        return exchanged;
    }

    @Override public void run() {
        try {
            loop();
        } finally {
            if (detachOnExit) detachUntilDone();
        }
    }

    private void loop() {
        int backoff = 100;
        while (!stopped && !isInterrupted()) {
            if (closed()) return;
            int fd = -1;
            try {
                refreshListeners();
                if (stopped || isInterrupted()) break;
                long caps = oem.serviceCaps();
                long helloDeadline = SystemClock.elapsedRealtime() + 350;
                fd = open();
                if (fd >= 0 && !stopped && !isInterrupted()) {
                    if (serve(fd, caps, helloDeadline)) backoff = 100;
                }
            } catch (Throwable disconnected) {
                DanpungClimate.log("공조 Binder 브리지 연결 종료");
            } finally {
                if (fd >= 0) close(fd);
            }
            if (stopped || isInterrupted()) break;
            if (closed()) return;
            try { Thread.sleep(backoff); }
            catch (InterruptedException stop) { return; }
            backoff = Math.min(2000, backoff * 2);
        }
    }
}
