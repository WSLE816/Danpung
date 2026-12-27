// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

/** Android가 알린 활성 연결과 DCore가 읽은 모뎀 옵션. 작업마다 새로 만들며 여러 스레드에서 읽는다. */
final class AppNetwork extends UpdateNetwork {
    private final ConnectivityManager manager;
    private final AppUpdate.Modem modem;

    AppNetwork(Context context, AppUpdate.Modem modem) {
        manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.modem = modem;
    }

    @Override int type() {
        NetworkInfo active = manager.getActiveNetworkInfo();
        return active != null && active.isConnected() ? active.getType() : -1;
    }

    @Override boolean modemAllowed() { return modem.on(); }
}
