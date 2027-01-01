// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import kr.danpung.dnative.DAaBridge;

import static kr.danpung.DanpungCcProto.*;
import static kr.danpung.AaCodecProbe.*;

/** Byte-accurate vectors with explicit rail affinities. No phone, system services or host-specific car settings are used. */
public final class AaControlWireTest {
    private final MessageDigest digest;
    private int cases;

    private AaControlWireTest() throws Exception {
        digest = MessageDigest.getInstance("SHA-256");
    }

    private void word(int n) {
        for (int i = 0; i < 32; i += 8) digest.update((byte)(n >>> i));
    }

    private void record(byte[] b) {
        word(b == null ? -1 : b.length);
        if (b != null) digest.update(b);
        cases++;
    }

    private void record(int[] words) {
        for (int n : words) word(n);
        cases++;
    }

    private void compare(String label, String expected) {
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(Integer.toHexString((b & 255) | 0x100).substring(1));
        String actual = cases + " " + hex;
        System.out.println("AA control " + label + " " + actual);
        if (!expected.equals(actual)) throw new AssertionError(label + " expected " + expected);
        cases = 0;
    }

    // Encode test inputs independently from either implementation.
    private static byte[] packet(int type, byte[]... fields) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if (type != 0) {
            b.write(type >> 8);
            b.write(type);
        }
        for (int i = fields.length - 1; i >= 0; i--) {
            byte[] body = fields[i];
            if (body == null) continue;
            b.write((type == LISTEN_REQUEST ? 1 : i + 1) * 8 + 2);
            int n = body.length;
            while (n >= 128) {
                b.write(n | 128);
                n >>>= 7;
            }
            b.write(n);
            b.write(body, 0, body.length);
        }
        return b.toByteArray();
    }

    private void layouts() {
        String[] custom = {"v2:stepper:TEMP_DRV,HEAT_DRV,FAN_SPEED,FAN_DIR:TEMP_PASS,VENT_PASS,DUAL",
                "v2:compact:STEER_HEAT,REAR_DEF,VENT_DRV:HEAT_RR,HEAT_RL,HEAT_PASS",
                "v2:stepper:AUTO,FAN_SPEED:-", "v2:compact:-:AC"};
        Random rand = new Random(20261218);
        for (int l = 1; l <= 7 + custom.length; l++) {
            int[] spec = l <= 7 ? presetSpec(l) : parseLayout(custom[l - 8]);
            if (spec == null) throw new AssertionError("layout " + l);
            record(declared(spec));
            for (int vent = 0; vent < 16; vent++) {
                word(configs(spec, vent));
                for (int steps : new int[]{0, 0x1fff, 0x1f0, 0xf35, 0x10f0, rand.nextInt(8192)}) {
                    for (int mask : new int[]{0, ALL, rand.nextInt() & ALL}) {
                        record(entry(spec, vent, steps, mask));
                        record(descriptor(spec, mask, vent, steps));
                        record(group(spec, mask, vent));
                        record(groupUpdate(spec, mask, vent));
                    }
                }
            }
        }
    }

    private void incoming(byte[] m, int kind) {
        if (kind == SET_REQUEST) {
            int[] set = new int[S_WORDS];
            if (!setRequest(m, set)) { word(-1); return; }
            record(set);
            decode(m, set[S_PROPERTY], set[S_PROPERTY_END]);
            record(setResponse(m, set, SET_FAILED));
            record(setResponse(m, set, OK));
        } else if (kind == LISTEN_REQUEST) {
            int[] spans = new int[128];
            int n = listeners(m, spans, 64);
            word(n);
            if (n < 0) return;
            int[] status = new int[n];
            for (int i = 0; i < n; i++) {
                boolean ok = decode(m, spans[2 * i], spans[2 * i + 1]);
                status[i] = ok && (i & 1) == 0 ? OK : LISTENER_FAILED;
            }
            record(Arrays.copyOf(spans, 2 * n));
            record(listenersResponse(m, spans, n, status));
        } else {
            word(action(m));
            cases++;
        }
    }

    private boolean decode(byte[] m, int begin, int end) {
        int[] v = new int[7];
        if (!property(m, begin, end, v)) { word(-1); return false; }
        record(v);
        for (int l = 1; l <= 7; l++) {
            word(pair(l, v, l));
            word(pairsMask(l, v, l));
        }
        return true;
    }

    private void inputs() {
        Random rand = new Random(15200510);
        byte[][] requests = new byte[21][];
        for (int p = 0; p < requests.length; p++) {
            byte[] prop = property(p, p & 15);
            record(prop);
            requests[p] = prop;
            byte[] wrap = packet(0, prop, new byte[]{42});
            for (byte[] requested : new byte[][]{prop, wrap}) {
                for (int kind = 1; kind <= 3; kind++) {
                    for (int raw : new int[]{0, 1, -1, -3, 127, 128, 0x80000000, 0x7fffffff,
                            Float.floatToRawIntBits(23.5f), rand.nextInt()}) {
                        byte[] v = value(kind, raw);
                        record(v);
                        record(changeEvent(requested, 0, requested.length, kind, raw, AVAILABLE));
                        byte[] msg = packet(SET_REQUEST, requested, v, (raw & 1) == 0 ? null : new byte[]{-126, 3, 17});
                        for (int end = 2; end <= msg.length; end++) incoming(Arrays.copyOf(msg, end), SET_REQUEST);
                    }
                }
                record(changeEvent(requested, 0, requested.length, VALUE_NONE, 0, UNAVAILABLE));
                incoming(packet(LISTEN_REQUEST, requested, prop, wrap), LISTEN_REQUEST);
            }
        }
        incoming(packet(LISTEN_REQUEST, requests), LISTEN_REQUEST);
        for (int n : new int[]{0, 1, 63, 64, 65}) {
            byte[][] many = new byte[n][];
            Arrays.fill(many, requests[0]);
            incoming(packet(LISTEN_REQUEST, many), LISTEN_REQUEST);
        }
        for (int n : new int[]{0, 127, 128, 1024, 8100}) {
            byte[] unknown = new byte[n];
            incoming(packet(SET_REQUEST, requests[10], value(VALUE_INT, -1), unknown), SET_REQUEST);
            incoming(packet(LISTEN_REQUEST, packet(0, requests[17], unknown)), LISTEN_REQUEST);
        }
        for (int i = 0; i < 2048; i++) {
            byte[] junk = new byte[1 + rand.nextInt(62)];
            rand.nextBytes(junk);
            incoming(packet(SET_REQUEST, junk, value(VALUE_BOOL, i & 1)), SET_REQUEST);
            incoming(packet(LISTEN_REQUEST, junk), LISTEN_REQUEST);
            incoming(packet(ACTION, junk), ACTION);
            incoming(packet(ACTION, new byte[]{8, (byte)(i & 127)}), ACTION);
        }
        record(directionsEvent(requests[20]));
    }

    private static void verifyBatch(int[] spec, byte[] request) {
        int[] output = new int[LISTEN_HEADER + MAX_LISTENERS * LISTEN_WORDS];
        Arrays.fill(output, -101);
        byte[] result = subscribe(request, spec, output);
        int[] trace = new int[LISTEN_TRACE];
        if (!Arrays.equals(result, subscribe(request, spec, trace)))
            throw new AssertionError("diagnostic listener replay changed ACK");
        int[] plan = new int[LISTEN_BUFFER];
        if (!Arrays.equals(result, subscribe(request, spec, plan)))
            throw new AssertionError("delivery plan changed the ACK");
        int[] spans = new int[MAX_LISTENERS * 2];
        int count = listeners(request, spans, MAX_LISTENERS);
        if (output[0] != count || (count < 0) != (result == null)) throw new AssertionError("count");
        if (count < 0) return;
        if (trace[0] != count || trace[1] != output[1] || trace[2] != request.length - 2)
            throw new AssertionError("listener trace header");
        int[] status = new int[count], fields = new int[7];
        int accepted = 0, seen = 0, next = LISTEN_PLAN + 1;
        for (int i = 0; i < count; i++) {
            int row = LISTEN_HEADER + i * LISTEN_WORDS;
            boolean valid = property(request, spans[2 * i], spans[2 * i + 1], fields);
            int mask = valid ? pairsMask(spec, fields, 0) : 0;
            if (valid) {
                spans[2 * i] = fields[5];
                spans[2 * i + 1] = fields[6];
            }
            if (output[row] != (valid ? fields[0] : -1) || output[row + 1] != (valid ? fields[1] : -1)
                    || output[row + 2] != (valid ? fields[2] : -1) || output[row + 3] != mask
                    || output[row + 4] != spans[2 * i] || output[row + 5] != spans[2 * i + 1]) {
                throw new AssertionError("subscription row " + i);
            }
            if (mask != 0) accepted++;
            else status[i] = LISTENER_FAILED;
            int base = 3 + 4 * i;
            if (trace[base] != output[row] || trace[base+1] != output[row+1]
                    || trace[base+2] != output[row+2] || trace[base+3] != status[i])
                throw new AssertionError("listener trace row " + i);
            for (int slot = 0; slot < LISTENER_SLOTS; slot++) {
                if ((mask & ~seen & (1 << slot)) == 0) continue;
                int from = fields[2] == 0 && areaBits(slot) != 0 ? -1 : fields[5];
                if (plan[next++] != slot || plan[next++] != from || plan[next++] != fields[6])
                    throw new AssertionError("first property or zone order " + slot);
            }
            seen |= mask;
        }
        if (plan[LISTEN_PLAN] != seen) throw new AssertionError("expanded subscription mask");
        if (output[1] != accepted || !Arrays.equals(result, listenersResponse(request, spans, count, status))) {
            throw new AssertionError("subscription response");
        }
        for (int i = LISTEN_HEADER + count * LISTEN_WORDS; i < output.length; i++)
            if (output[i] != -101) throw new AssertionError("write beyond reported length");
    }

    private static void commands() {
        int[] old = new int[S_WORDS], decoded = new int[7], full = new int[COMMAND_WORDS];
        for (int l = 1; l <= 7; l++) {
            int[] spec = presetSpec(l);
            for (int p = 0; p < LISTENER_SLOTS; p++) {
                byte[] prop = property(p);
                for (byte[] input : new byte[][]{prop, packet(0, prop), new byte[]{18, 1, 42}}) {
                    for (int k = VALUE_INT; k <= VALUE_BOOL; k++) {
                        int raw = k == VALUE_FLOAT ? Float.floatToIntBits(23.5f) : k == VALUE_BOOL ? 1 : -2;
                        byte[] m = packet(SET_REQUEST, input, value(k, raw), new byte[]{5, 11});
                        if (!setRequest(m, old) || !DAaBridge.nativeControlSet(m, spec, 17, 255, full))
                            throw new AssertionError("rejected request");
                        boolean valid = property(m, old[0], old[1], decoded);
                        if (valid) { old[0] = decoded[5]; old[1] = decoded[6]; }
                        int slot = valid ? pair(spec, decoded, 17) : -1;
                        int goal = slot < 0 ? 0 : target(slot, old[S_KIND], old[S_VALUE], 17, 255);
                        if (!Arrays.equals(old, Arrays.copyOf(full, S_WORDS)) || full[S_PAIR] != slot
                                || full[S_TARGET] != goal || full[S_PROPERTY_ID] != (valid ? decoded[0] : -1)
                                || full[S_BITS] != (valid ? decoded[2] : -1)
                                || !Arrays.equals(setResponse(m, old, SET_FAILED), setResponse(m, full, SET_FAILED)))
                            throw new AssertionError("command mismatch " + l + "/" + p);
                    }
                }
            }
        }
        int[] spec = presetSpec(3);
        if (DAaBridge.nativeControlSet(packet(LISTEN_REQUEST, property(PAIR_FAN)), spec, 0, 0, full)
                || DAaBridge.nativeControlSet(new byte[]{(byte)128, 1, 10, -1}, spec, 0, 0, full))
            throw new AssertionError("wrong channel operation or bad length");
        byte[] fan = packet(SET_REQUEST, property(PAIR_FAN), value(VALUE_INT, 5));
        int[] queue = new int[QUEUED_WORDS];
        // A wrapped, full queue. The active head cannot be superseded, the next
        // waiting request can. A replacement must keep its original queue slot.
        for (int pending : new int[]{-1, 0, 1, 2}) {
            Arrays.fill(queue, -1);
            queue[S_HEAD] = 3;
            queue[S_COUNT] = 4;
            queue[S_ACTIVE] = 1;
            queue[S_SLOTS + 3] = PAIR_FAN;
            if (pending >= 0) queue[S_SLOTS + pending] = PAIR_FAN;
            if (!DAaBridge.nativeControlSet(fan, spec, 0, 0, queue) || queue[S_SHOWN] != 5
                    || queue[S_REASON] != (pending < 0 ? 4 : 0) || queue[S_DEST] != pending
                    || queue[S_REPLACE] != (pending < 0 ? 0 : 1))
                throw new AssertionError("wrapped SET queue " + pending);
        }
        for (float f : new float[]{-0.25f, 0.25f, 0.24999999f, -1.75f, 22.25f, Float.NaN,
                Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            int[] request = new int[QUEUED_WORDS];
            byte[] temp = packet(SET_REQUEST, property(0), value(VALUE_FLOAT, Float.floatToRawIntBits(f)));
            if (!DAaBridge.nativeControlSet(temp, spec, 0, 0, request)
                    || request[S_SHOWN] != Math.max(-9999, Math.min(9999, Math.round(f * 2f))))
                throw new AssertionError("ev=8 half degree " + f);
        }
    }

    private static void subscriptions() {
        Random random = new Random(7131);
        for (int l = 1; l <= 7; l++) {
            int[] spec = presetSpec(l);
            for (int n : new int[]{0, 1, 7, 21, 64, 65}) {
                byte[][] props = new byte[n][];
                for (int i = 0; i < n; i++) {
                    byte[] p = property(i % LISTENER_SLOTS);
                    props[i] = i % 3 == 0 ? packet(0, p) : p;
                }
                verifyBatch(spec, packet(LISTEN_REQUEST, props));
                for (int i = 0; i < n; i += 3) random.nextBytes(props[i]);
                verifyBatch(spec, packet(LISTEN_REQUEST, props));
            }
            verifyBatch(spec, packet(LISTEN_REQUEST, new byte[8187]));
            verifyBatch(spec, new byte[]{(byte)128, 3, 10, -128});
        }
        int[] all = presetSpec(3), seats = {SEAT_HEAT, AREA_SEAT, 0, 0};
        if (pair(all, seats, 0) != -1 || pairsMask(all, seats, 0) != 0x3c00)
            throw new AssertionError("multi-seat SET refused, LISTEN fanned out");
        int[] shortOutput = {99, 100};
        if (subscribe(packet(LISTEN_REQUEST, property(PAIR_FAN)), all, shortOutput) != null || shortOutput[0] != -1)
            throw new AssertionError("partial response");
    }

    private static void channelRouting() {
        int[] note = new int[4];
        for (int kind = 0; kind <= 65535; kind++) {
            byte[] frame = {(byte)(kind >>> 8), (byte)kind};
            int mode = DAaBridge.projection(203, note, frame, 0, 0);
            int want = kind == LISTEN_REQUEST ? 1 : kind == SET_REQUEST ? 2 : 0;
            if (mode != want || DAaBridge.projection(203, note, frame, 1, 0) != kind)
                throw new AssertionError("channel routing " + kind);
            if (mode == 0 && !Arrays.equals(note, kind == ACTION ?
                    new int[]{10,0,0,0} : new int[]{12,kind,2,2}))
                throw new AssertionError("unrecognized action or command " + kind);
        }
        int[] sets = new int[6];
        for (int i=0; i<16; i++) {
            int at = i & 3;
            if (DAaBridge.projection(204,sets,null,at,21)!=1
                    || DAaBridge.projection(204,sets,null,at,21)!=2
                    || DAaBridge.projection(204,sets,null,at,0)>=0
                    || DAaBridge.projection(88,sets,null,0,0)!=(1<<21)
                    || DAaBridge.projection(204,sets,null,at,-1)!=0
                    || DAaBridge.projection(88,sets,null,0,0)!=0)
                throw new AssertionError("head or pending mask " + i);
        }
        System.out.println("Channel 13 headers=65536 SET ring=16");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) System.load(args[0]);
        AaControlWireTest t = new AaControlWireTest();
        t.layouts();
        t.compare("layouts", "12683 1bf50d6da9cbb35c70018e55ebde4819a0f55a8a54789a422e762270a3d4dcdc");
        commands();
        subscriptions();
        channelRouting();
        t.inputs();
        t.compare("requests", "21709 bb514b392ff709849002b8660766c2b2f93a5a2daafc2abce6e6fc600d877c3d");
    }
}
