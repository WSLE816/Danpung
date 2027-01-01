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
    private final int[] poll = new int[8];
    private final DClimateOem oem;
    private final DClimateListeners.Slot[] slots;
    private final long started;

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
            DClimateProtocol.bind();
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
            transition("closed", rc, started, bridge == null ? 0 : bridge.poll[0]);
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
        for (int failures = 1; ; ++failures) {
            boolean complete = true;
            for (DClimateListeners.Slot slot : slots) complete &= slot.detachAll();
            if (complete) return true;
            long wait = DClimateProtocol.retry(failures);
            if (wait < 0) return false;
            try { Thread.sleep(wait); }
            catch (InterruptedException stopped) { return false; }
        }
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
        if (!DClimateProtocol.callHeader(packet)) throw new IOException("DCB1 header");
        input.readFully(packet, DClimateProtocol.HEADER, 42);
        return packet;
    }

    void serve(InputStream input, OutputStream output) throws Exception {
        serve(input, output, 0);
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
            DClimateProtocol.schedule(0, poll, SystemClock.elapsedRealtime(), idleMs);
            byte[][][] sent = new byte[slots.length][][];
            while (true) {
                int wait = DClimateProtocol.schedule(1, poll, SystemClock.elapsedRealtime(), idleMs);
                if (wait == 0) wait = DClimateProtocol.schedule(events(output, sent) ? 3 : 2,
                        poll, SystemClock.elapsedRealtime(), idleMs);
                byte[] packet = incoming.poll(wait, TimeUnit.MILLISECONDS);
                if (packet == EOF) return;
                if (packet == INVALID) throw new IOException("DCB1 stream");
                boolean callReady = packet != null && packet != WAKE;
                if (callReady) {
                    DClimateProtocol.Call call = DClimateProtocol.call(packet, packet.length);
                    if (call == null) throw new IOException("DCB1 CALL");
                    output.write(oem.execute(call));
                }
                long now = SystemClock.elapsedRealtime();
                int plan = DClimateProtocol.schedule(callReady ? 6 : packet == null && incoming.isEmpty() ? 4 : 5,
                        poll, now, idleMs);
                if ((plan & 1) != 0) transition("served", 0, started, poll[0]);
                if ((plan & 2) != 0 && (refreshListeners() || oem.serviceCaps() != caps)) return;
                if ((plan & 4) != 0 && incoming.isEmpty()
                        && DClimateProtocol.schedule(7,poll,now,0) == 1) {
                    for (DClimateListeners.Slot slot : slots) slot.refreshHeating(now - started);
                }
            }
        } finally {
            reader.interrupt();
        }
    }
}
