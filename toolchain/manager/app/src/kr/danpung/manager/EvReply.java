// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Credentials;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.UUID;

/** The OEM broadcast queue delivers only to a registered Android app.
 * One operation, including the optional wait for the map key, owns this receiver.
 * DCore alone requests the lookup, authenticates our peer and validates the reply. */
final class EvReply extends BroadcastReceiver {
    private static final String GIS = "com.hkmc.telematics.gis.";
    private static final String ROUTE = "com.hkmc.intent.action.Response_Info_Destination";
    private final String action;
    final String id = UUID.randomUUID().toString().replace("-", "");
    private Context owner;
    private volatile boolean forwarding;

    EvReply(Context app, boolean destination) {
        action = destination ? ROUTE : GIS + "action.RESPONSE_NEAREST_CHARGING_STATION";
        app.registerReceiver(this, new IntentFilter(action),
                "android.permission.WRITE_SECURE_SETTINGS", null);
        owner = app;
    }

    void close() {
        Context app = owner;
        owner = null;
        if (app != null) {
            try { app.unregisterReceiver(this); }
            catch (RuntimeException detached) { /* No further replies accepted. */ }
        }
    }

    @Override public void onReceive(Context ctx, final Intent reply) {
        if (owner == null || forwarding || reply == null || isInitialStickyBroadcast()
                || !action.equals(reply.getAction())) return;
        final int received = (int)SystemClock.elapsedRealtime();
        forwarding = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try { forward(reply, received); }
                catch (IOException closed) { /* Only a live DCore request may receive the data. */ }
                catch (RuntimeException invalid) { /* Malformed extras. */ }
                finally { forwarding = false; }
            }
        }, "EV-reply").start();
    }

    private void forward(Intent intent, int received) throws IOException {
        LocalSocket socket = new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress("dp105.ev." + id, LocalSocketAddress.Namespace.ABSTRACT));
            Credentials peer = socket.getPeerCredentials();
            if (peer == null || peer.getUid() != 0) return;
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeInt(received);
            if (ROUTE.equals(action)) {
                out.writeInt(4);
                out.writeInt(intent.getIntExtra("has_dest", -1));
                label(out, intent.getStringExtra("poi"));
                label(out, intent.getStringExtra("address"));
            } else {
                out.writeInt(1);
                out.writeFloat(intent.getFloatExtra(GIS + "extra.REMAIN_DISTANCE", Float.NaN));
                out.writeInt(intent.getIntExtra(GIS + "extra.REMAIN_DISTANCE_UNIT", -1));
                label(out, intent.getStringExtra(GIS + "extra.NAME"));
                label(out, intent.getStringExtra(GIS + "extra.ADDR"));
            }
            out.flush();
        } finally { socket.close(); }
    }

    private static void label(DataOutputStream out, String value) throws IOException {
        if (value != null && value.length() > 256) throw new IOException();
        byte[] bytes = value == null ? new byte[0] : value.getBytes("UTF-8");
        out.writeInt(bytes.length);
        out.write(bytes);
    }
}
