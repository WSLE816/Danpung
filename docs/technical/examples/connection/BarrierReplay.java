package kr.danpung.usbexisting;

import android.os.Message;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/** 실제 beforeMessage()를 호출한다. 합성 대기열은 재예약된 메시지와 지연값을 보관한다. */
public final class BarrierReplay implements InvocationHandler {
    private final Object service = new Object();
    private Message queued;
    private long delay;
    private boolean stopping = true;
    private boolean canQueue = true;

    public Object invoke(Object proxy, Method method, Object[] args) {
        switch (method.getName()) {
        case "handlerOwner":
            return service;
        case "cpStopping":
            return stopping;
        case "enqueue":
            queued = canQueue ? (Message) args[1] : null;
            delay = (Long) args[2];
            return canQueue;
        default:
            throw new AssertionError(method.getName());
        }
    }

    private void run() {
        Class<?> runtimeType = DanpungPendingSwitch.Runtime.class;
        SwitchFixture.useRuntime((DanpungPendingSwitch.Runtime)
                Proxy.newProxyInstance(runtimeType.getClassLoader(), new Class<?>[]{runtimeType}, this));

        Object handler = new Object();
        Message current = Message.obtain();
        current.what = 0;
        current.arg1 = 12;
        current.arg2 = 34;
        current.obj = new Object();
        Object selected = current.obj;
        Message expired = null;
        int prior = 0;
        for (int attempt = 0; attempt < 3; attempt++) {
            queued = null;
            ConnectionReplay.check(!DanpungPendingSwitch.beforeMessage(handler, current), "현재 실행 유예");
            ConnectionReplay.check(queued != null && queued != current && delay == 250, "새 메시지를 250 ms 후 예약");
            // A queued copy carries a one-use ticket in arg2. The hook restores the
            // original argument only on entry, before stock code can receive it.
            ConnectionReplay.check(current.what == 0 && current.arg1 == 12 && current.arg2 == 34
                    && current.obj == selected, "호출 진입 시 원래 선택과 인자 복원");
            ConnectionReplay.check(queued.what == 0 && queued.arg1 == 12 && queued.obj == selected
                    && queued.arg2 > 0 && queued.arg2 != 34 && queued.arg2 != prior, "새 유예 번호");
            prior = queued.arg2;
            if (attempt == 0) {
                expired = Message.obtain();
                expired.what = queued.what;
                expired.arg1 = queued.arg1;
                expired.arg2 = queued.arg2;
                expired.obj = queued.obj;
            }
            current = queued;
        }
        queued = null;
        ConnectionReplay.check(DanpungPendingSwitch.beforeMessage(handler, current) && queued == null,
                "세 번 이후에는 원래 처리를 진행");
        ConnectionReplay.check(current.what == 0 && current.arg1 == 12 && current.arg2 == 34
                && current.obj == selected, "순정 인계 시 선택 대상과 인자 보존");
        ConnectionReplay.check(!DanpungPendingSwitch.beforeMessage(handler,expired) && queued == null,
                "처리한 메시지 사본은 재사용 불가");
        canQueue = false;
        ConnectionReplay.check(DanpungPendingSwitch.beforeMessage(handler, current)
                && current.arg1 == 12 && current.arg2 == 34 && current.obj == selected, "재예약 실패 시 원래 처리");
        canQueue = true;
        stopping = false;
        queued = null;
        ConnectionReplay.check(DanpungPendingSwitch.beforeMessage(handler, current) && queued == null,
                "종료 장벽 해제 시 즉시 진행");
        System.out.println("CP 종료 중  250 + 250 + 250 ms 유예, 네 번째는 진행, 재예약 실패 시에도 진행");
    }

    public static void main(String[] args) {
        new BarrierReplay().run();
    }
}
