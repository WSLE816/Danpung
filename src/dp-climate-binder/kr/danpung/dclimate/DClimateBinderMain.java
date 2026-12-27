// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dclimate;

import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import java.io.DataInputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** DCore owns the other end of the inherited socket. Only the serving thread writes frames. */
public final class DClimateBinderMain {
    private static final byte[] EOF = new byte[0], INVALID = new byte[0];
    /** TD-070: an OEM callback has stored a new event. Never a packet of its own. */
    static final byte[] WAKE = new byte[0];
    private static final int IDLE_MS = 100;
    // A turning knob or a burst of callbacks reaches DCore at most once per gap.
    static final int EVENT_GAP_MS = 40;
    private final DClimateOem oem;
    private final DClimateListeners.Slot[] slots;
    private final long started;
    private int served;

    DClimateBinderMain(DClimateOem oem, DClimateListeners.Slot[] slots, long started) {
        this.oem = oem;
        this.slots = slots;
        this.started = started;
    }

    private static void transition(String stage, int rc, long started, int count) {
        Log.i("DanpungClimate", "climbridge v=1 side=binder stage=" + stage + " rc=" + rc
                + " ms=" + (SystemClock.elapsedRealtime() - started) + " n=" + count);
    }

    public static void main(String[] args) {
        FileInputStream input = new FileInputStream(FileDescriptor.in);
        FileOutputStream output = new FileOutputStream(FileDescriptor.out);
        System.setOut(System.err);
        long started = SystemClock.elapsedRealtime();
        transition("start", 0, started, 0);
        DClimateBinderMain bridge = null;
        int rc = -1;
        try {
            bridge = new DClimateBinderMain(new DClimateOem(), new DClimateListeners.Slot[] {
                    new DClimateListeners.Slot(1), new DClimateListeners.Slot(2)}, started);
            bridge.serve(input, output);
            rc = 0;
        } catch (Throwable disconnected) {
            // An invalid stream or failed write ends this private session. DCore supervises retries.
        } finally {
            try { output.close(); } catch (IOException ignored) {}
            try { input.close(); } catch (IOException ignored) {}
            if (bridge != null && !bridge.detach()) rc = -1;
            transition("closed", rc, started, bridge == null ? 0 : bridge.served);
        }
        System.exit(rc == 0 ? 0 : 1);
    }

    private boolean refreshListeners() {
        boolean changed = false;
        for (DClimateListeners.Slot slot : slots) {
            try {
                IBinder binder = oem.service(slot.service);
                changed |= slot.attach(binder != null && binder.isBinderAlive() ? binder : null);
            } catch (Exception unavailable) {
                // DATC and BCM can come up independently. Retry discovery on the next refresh.
            }
        }
        return changed;
    }

    private boolean detach() {
        // Reuse the registered token on ambiguous failures. Binder death also invalidates the token.
        for (int attempt = 0; attempt < 3; attempt++) {
            boolean complete = true;
            for (DClimateListeners.Slot slot : slots) complete &= slot.detachAll();
            if (complete) return true;
            if (attempt < 2) {
                try { Thread.sleep(100); }
                catch (InterruptedException stopped) { return false; }
            }
        }
        return false;
    }

    private boolean events(OutputStream output, byte[][][] sent) throws IOException {
        boolean wrote = false;
        for (int s = 0; s < slots.length; s++) {
            byte[][] latest = slots[s].snapshot();
            for (int i = 0; i < latest.length; i++) {
                if (latest[i] != null && (sent[s] == null || latest[i] != sent[s][i])) {
                    output.write(latest[i]);
                    wrote = true;
                }
            }
            sent[s] = latest;
        }
        return wrote;
    }

    // A socketpair is a byte stream. EOF between frames is distinct from a truncated CALL.
    static byte[] readCall(DataInputStream input) throws IOException {
        int first = input.read();
        if (first < 0) return EOF;
        byte[] packet = new byte[DClimateProtocol.HEADER + 42];
        packet[0] = (byte)first;
        input.readFully(packet, 1, DClimateProtocol.HEADER - 1);
        if (first != 'D' || packet[1] != 'C' || packet[2] != 'B' || packet[3] != '1'
                || packet[4] != 2 || packet[5] != DClimateProtocol.CALL || packet[6] != 42 || packet[7] != 0)
            throw new IOException("DCB1 header");
        input.readFully(packet, DClimateProtocol.HEADER, 42);
        return packet;
    }

    void serve(InputStream input, OutputStream output) throws Exception {
        serve(input, output, IDLE_MS);
    }

    void serve(final InputStream input, OutputStream output, int idleMs) throws Exception {
        refreshListeners();
        int listening = 0;
        for (DClimateListeners.Slot slot : slots) if (slot.listening()) listening++;
        transition("listeners", listening == slots.length ? 0 : -1, started, listening);
        long caps = oem.serviceCaps();
        transition("caps", 0, started, Long.bitCount(caps));
        output.write(DClimateProtocol.hello(oem.abi, caps));
        transition("hello", 0, started, Long.bitCount(oem.abi));

        // A blocking reader notices EOF even when DCore has no CALL to send. A bounded queue
        // leaves the serving thread free to forward DATC/BCM callbacks while the socket is idle.
        final ArrayBlockingQueue<byte[]> incoming = new ArrayBlockingQueue<byte[]>(1);
        Thread reader = new Thread("dclimate-read") {
            @Override public void run() {
                DataInputStream stream = new DataInputStream(input);
                try {
                    while (true) {
                        byte[] packet;
                        try { packet = readCall(stream); }
                        catch (IOException invalid) { packet = INVALID; }
                        incoming.put(packet);
                        if (packet == EOF || packet == INVALID) return;
                    }
                } catch (InterruptedException stopped) { /* Serving thread is ending. */ }
            }
        };
        reader.setDaemon(true);
        reader.start();
        for (DClimateListeners.Slot slot : slots) slot.wake = incoming;
        try {
            long refreshAt = SystemClock.elapsedRealtime() + 1000;
            boolean heatingDue = false;
            byte[][][] sent = new byte[slots.length][][];
            long eventsAt = 0;
            while (true) {
                long wait = eventsAt - SystemClock.elapsedRealtime();
                if (wait <= 0) {
                    if (events(output, sent)) eventsAt = SystemClock.elapsedRealtime() + EVENT_GAP_MS;
                    wait = idleMs;
                }
                byte[] packet = incoming.poll(wait, TimeUnit.MILLISECONDS);
                if (packet == EOF) return;
                if (packet == INVALID) throw new IOException("DCB1 stream");
                if (packet != null && packet != WAKE) {
                    DClimateProtocol.Call call = DClimateProtocol.call(packet, packet.length);
                    if (call == null) throw new IOException("DCB1 CALL");
                    output.write(oem.execute(call));
                    if (served < Integer.MAX_VALUE) served++;
                    if (served == 1) transition("served", 0, started, served);
                }
                long now = SystemClock.elapsedRealtime();
                if (now >= refreshAt) {
                    // DCore resets its caches and reads a fresh HELLO from the replacement child.
                    if (refreshListeners() || oem.serviceCaps() != caps) return;
                    heatingDue = true;
                    refreshAt = now + 1000;
                }
                // DCore can issue reads on the same one-second cadence. Keep the
                // refresh pending until the next idle poll even when they coincide.
                if (heatingDue && packet == null && incoming.isEmpty()) {
                    heatingDue = false;
                    for (DClimateListeners.Slot slot : slots) slot.refreshHeating(now - started);
                }
            }
        } finally {
            reader.interrupt();
        }
    }
}
