package kr.danpung.dnative;

/** JNI 사용 여부와 무관하게 적용하는 계기판 차선 도형과 색상 규칙. */
public final class DLanesCodec {
    private DLanesCodec() { }

    // 각 행은 순정 슬롯 순서로 방향과 도형 번호를 담는다.
    private static final int[][] PAIRS = {
        {1, 7, 0x09, 0x0c}, {1, 8, 0x09, 0x0d}, {1, 3, 0x10, 0x12},
        {1, 2, 0x10, 0x13}, {7, 5, 0x0e, 0x0a}, {8, 5, 0x0f, 0x0a}
    };
    private static final int[][] TRIPLES = {
        {1, 3, 4, 0x2a, 0x2c, 0x2d}, {1, 7, 5, 0x25, 0x27, 0x38},
        {1, 3, 7, 0x2f, 0x31, 0x35}
    };

    // Java fallback and diagnostic mirror of the native row classifier.
    public static int stockRowReason(int state, int a, int b, int c) {
        if ((state & 0xc0) != 0) return 3; // OEM symbol flags
        if (a == 0 && b == 0 && c == 0) return 4;
        if (!knownGroup(a, b, c)) return 2;
        int white = c != 0 ? 21 : b != 0 ? 5 : 1;
        if (state == white) return 0;
        return (state & 3) != 0 && (state & ~(white * 3)) == 0 ? 1 : 5;
    }

    static int stockDirections(byte[] f) {
        if (f == null || f.length < 67 || (f[0] & 255) != 0xf1) return 0;
        int count = f[1] & 255, pockets = f[2] & 255;
        int left = 32 - Integer.numberOfLeadingZeros(pockets >>> 4);
        int right = 32 - Integer.numberOfLeadingZeros(pockets & 15);
        if (count > 16 || left + right >= count) return 0;
        int mask = 0;
        for (int lane = 0; lane < count; lane++) {
            int at = 19 + lane * 3;
            int a = f[at] & 255, b = f[at + 1] & 255, c = f[at + 2] & 255;
            int reason = stockRowReason(f[3 + lane] & 255, a, b, c);
            if (reason == 1 || reason == 5) return 0;
            if (reason == 0) mask |= (1 << family(a)) | (1 << family(b)) | (1 << family(c));
        }
        return mask >>> 1;
    }

    static boolean renderJunction(byte[] layout, int choice, byte[] out) {
        int target = choice == 5 ? 1 : choice;
        if (target < 1 || target > 4 || out == null || layout == null || out.length != layout.length
                || (stockDirections(layout) & (1 << (target - 1))) == 0) return false;
        System.arraycopy(layout, 0, out, 0, layout.length);
        for (int lane = 0; lane < (out[1] & 255); lane++) {
            int at = 19 + 3 * lane;
            int a = layout[at] & 255, b = layout[at + 1] & 255, c = layout[at + 2] & 255;
            if (stockRowReason(layout[3 + lane] & 255, a, b, c) != 0) continue;
            if (family(a) != target && (family(b) == target || family(c) == target)) {
                write(out, lane, 2, target == 2 ? 3 : target == 3 ? 7 : 5, 0, 0);
            } else {
                int state = 0;
                for (int slot = 0; slot < 3; slot++) {
                    int code = layout[at + slot] & 255;
                    if (code != 0) {
                        int colour = family(code) != target ? 3 : choice == 1 ? 1 : 2;
                        state |= colour << (2 * slot);
                    }
                }
                out[3 + lane] = (byte)state;
            }
        }
        return true;
    }

    static int compareJunction(int stock, int phone, int stockAge, int phoneAge, int kmh,
                               int min, int max, int flags) {
        if (stock <= 0 || phone < 1 || phone > 10000000 || stockAge < 0 || stockAge > 600000
                || phoneAge < 0 || phoneAge > 600000 || min < -250 || min > 0 || max > 250 || max < 0
                || (flags & ~0x1ff1f) != 0 || (flags >>> 8) == 511) return DLanesBridge.UNRELIABLE;
        int stockSpeed = Math.max(kmh, flags >>> 8);
        boolean passed = kmh > 0 && ((long) phoneAge * kmh >= phone * 3600L
                || (long) stockAge * stockSpeed >= stock * 3600L);
        if (passed && (flags & DLanesBridge.STOPPED) == 0) return DLanesBridge.UNRELIABLE;
        if ((flags & DLanesBridge.PAIRED) == 0 || kmh != 0 && (phoneAge > 10000 || stockAge > 2500))
            return DLanesBridge.BRIDGE_AGE;
        long skew = phoneAge - stockAge;
        if (passed || kmh < 0 && (phoneAge > 2500 || Math.abs(skew) > 250)) return DLanesBridge.UNRELIABLE;
        long delta = ((long) phone - stock) * 3600L - skew * Math.max(kmh, 0);
        int coarse = (phone >= 1000 ? 100 : 0) + (stock >= 1000 ? 100 : 0);
        boolean delayed = kmh > 0 && phoneAge > 2500;
        long margin = (50 + coarse) * 3600L + (delayed ? phoneAge * 144L : 0L);
        if (delta > margin && (flags & DLanesBridge.ALLOW_THROUGH) != 0) return DLanesBridge.THROUGH;
        if (coarse != 0 || delta < min * 3600L || delta > max * 3600L) return DLanesBridge.NO_MATCH;
        if (!delayed && (flags & DLanesBridge.ALLOW_TURN) != 0 && Math.abs(delta) <= 50 * 3600L)
            return DLanesBridge.TURN;
        if ((flags & DLanesBridge.SAME_TURN) != 0 && Math.abs(delta) <= 70 * 3600L) return DLanesBridge.BRIDGE_DRIFT;
        return DLanesBridge.NO_MATCH;
    }

    public static boolean knownGroup(int a, int b, int c) {
        if (b == 0 && c == 0) return a >= 1 && a <= 8;
        if (c == 0) {
            for (int[] row : PAIRS) if (row[2] == a && row[3] == b) return true;
        } else {
            for (int[] row : TRIPLES) if (row[3] == a && row[4] == b && row[5] == c) return true;
        }
        return false;
    }

    public static boolean known(int code) {
        if (code >= 1 && code <= 8) return true;
        for (int[] pair : PAIRS) if (code == pair[2] || code == pair[3]) return true;
        for (int[] triple : TRIPLES)
            if (code == triple[3] || code == triple[4] || code == triple[5]) return true;
        return false;
    }

    /** 순정 프레임에만 존재하는 도형도 재도색 시 기존 가족을 보존한다. */
    public static int family(int code) {
        switch (code) {
            case 1: case 0x09: case 0x10: case 0x25: case 0x2a: case 0x2f: return 1;
            case 2: case 3: case 4: case 0x11: case 0x12: case 0x13:
            case 0x2b: case 0x2c: case 0x2d: case 0x31: return 2;
            case 6: case 7: case 8: case 0x0b: case 0x0c: case 0x0d: case 0x0e:
            case 0x0f: case 0x27: case 0x35: return 3;
            case 5: case 0x0a: case 0x2e: case 0x38: return 4;
            default: return 0;
        }
    }

    private static int preferred(int a, int b) {
        if (a == 2 || b == 2) return 2;
        if (a == 1 || b == 1) return 1;
        return 3;
    }

    private static int addColour(int colours, int arrow, int colour) {
        int shift = 2 * arrow;
        int old = (colours >>> shift) & 3;
        if (old != 0) colour = preferred(old, colour);
        return (colours & ~(3 << shift)) | (colour << shift);
    }

    private static boolean write(byte[] frame, int lane, int state, int a, int b, int c) {
        int at = 19 + lane * 3;
        frame[3 + lane] = (byte) state;
        frame[at] = (byte) a;
        frame[at + 1] = (byte) b;
        frame[at + 2] = (byte) c;
        return true;
    }

    // dirs의 방향 번호 비트 및 colours의 방향별 2비트는 입력 순서에 독립적이다.
    private static boolean exact(byte[] frame, int lane, int dirs, int colours) {
        if ((dirs & (dirs - 1)) == 0) {
            int a = Integer.numberOfTrailingZeros(dirs);
            return write(frame, lane, (colours >>> (2 * a)) & 3, a, 0, 0);
        }
        for (int[] pair : PAIRS) {
            int a = pair[0], b = pair[1];
            if (dirs != ((1 << a) | (1 << b))) continue;
            int main = (colours >>> (2 * a)) & 3, other = (colours >>> (2 * b)) & 3;
            if (main == 3 && other == 1) return write(frame, lane, 1, b, 0, 0);
            if (main == 3 && other == 2) main = 1;
            return write(frame, lane, main | (other << 2), pair[2], pair[3], 0);
        }
        for (int[] triple : TRIPLES) {
            int a = triple[0], b = triple[1], c = triple[2];
            if (dirs != ((1 << a) | (1 << b) | (1 << c))) continue;
            int colour = (colours >>> (2 * a)) & 3;
            if (((colours >>> (2 * b)) & 3) == colour && ((colours >>> (2 * c)) & 3) == colour)
                return write(frame, lane, colour * 0x15, triple[3], triple[4], triple[5]);
        }
        return false;
    }

    private static final int RIGHT = (1 << 2) | (1 << 3) | (1 << 4);
    private static final int LEFT = (1 << 6) | (1 << 7) | (1 << 8);
    private static int merge(int dirs, int side, int standard, int hint) {
        int sideDirs = dirs & side;
        if ((sideDirs & (sideDirs - 1)) == 0) return dirs;
        int representative = ((1 << hint) & side) != 0 ? hint : standard;
        return (dirs & ~side) | (1 << representative);
    }

    static boolean encodeLane(byte[] frame, int lane, int laneCount, int packed, int hint) {
        int size = packed & 3;
        if (frame == null || laneCount < 1 || laneCount > 16 || lane < 0 || lane >= laneCount
                || frame.length < 19 + laneCount * 3 || (frame[0] & 255) != 0xf1 || size == 0 || hint < 0 || hint > 8
                || (packed & ~0x07f3f3f3) != 0) return false;
        boolean legacy = (packed & 0x04000000) != 0;
        int dirs = 0, colours = 0;
        for (int i = 0; i < 3; i++) {
            int arrow = (packed >>> (4 + 8 * i)) & 15;
            int colour = (packed >>> (8 + 8 * i)) & 3;
            if (i >= size) {
                if (arrow != 0 || colour != 0) return false;
                continue;
            }
            if (arrow < 1 || arrow > 8 || colour == 0) return false;
            dirs |= 1 << arrow;
            colours = addColour(colours, arrow, legacy ? 1 : colour);
        }
        return encodeDirections(frame, lane, laneCount, dirs, colours, hint, legacy);
    }

    private static boolean encodeDirections(byte[] frame, int lane, int laneCount, int dirs,
                                            int colours, int hint, boolean legacy) {
        if (exact(frame, lane, dirs, colours)) return true;
        if (legacy) return false;

        int tier = 3;
        for (int a = 1; a <= 8; a++)
            if ((dirs & (1 << a)) != 0) tier = preferred(tier, (colours >>> (2 * a)) & 3);
        int active = 0;
        for (int a = 1; a <= 8; a++)
            if (((colours >>> (2 * a)) & 3) == tier) active |= 1 << a;
        if (exact(frame, lane, active, colours)) return true;
        active = merge(merge(active, RIGHT, 3, hint), LEFT, 7, hint);
        // 병합 후 모든 생존 방향은 같은 추천 계층이다.
        int uniform = 0x15555 * tier;
        if (exact(frame, lane, active, uniform)) return true;

        int matches = active & (1 << hint);
        if (matches == 0 && family(hint) == 2) matches = active & RIGHT;
        if (matches == 0 && family(hint) == 3) matches = active & LEFT;
        if (matches != 0) return exact(frame, lane, matches, uniform);
        if ((active & LEFT) != 0 && (active & RIGHT) != 0) {
            if (laneCount == 1 || (lane > 0 && lane < laneCount - 1)) return false;
            active &= lane == 0 ? LEFT : RIGHT;
        } else if ((active & (1 << 1)) != 0) {
            return write(frame, lane, tier, 1, 0, 0);
        } else if ((active & (LEFT | RIGHT)) != 0) {
            active &= LEFT | RIGHT;
        }
        return exact(frame, lane, active, uniform);
    }

    static int recolourFrame(byte[] src, int maneuver, int dim, boolean highlight, byte[] out) {
        if (src == null || out == null || out.length != src.length || src.length < 67
                || (src[0] & 255) != 0xf1 || maneuver < 1 || maneuver > 4)
            return -1;
        int count = src[1] & 255;
        if (count < 1 || count > 16) return -1;
        System.arraycopy(src, 0, out, 0, src.length);
        int matched = 0;
        for (int lane = 0; lane < count; lane++) {
            int state = src[3 + lane] & 255, at = 19 + lane * 3;
            boolean match = false;
            for (int i = 0; i < 3; i++) {
                if (((state >>> (2 * i)) & 3) != 0 && family(src[at + i] & 255) == maneuver)
                    match = true;
            }
            if (match) matched++;
            if (src[at] == 0) continue;
            int result = state;
            for (int i = 0; i < 3; i++) {
                int shift = 2 * i, colour = (state >>> shift) & 3, fam = family(src[at + i] & 255);
                if (colour == 0 || fam == 0) continue;
                if (fam == maneuver) {
                    if (highlight) colour = 2;
                } else if ((dim == 2 && (!match || i != 0)) || (dim == 1 && !match)) {
                    colour = 3;
                }
                result = (result & ~(3 << shift)) | (colour << shift);
            }
            if ((result & 3) == 3 && (((result >>> 2) & 3) == 2 || ((result >>> 4) & 3) == 2))
                result = (result & ~3) | 1;
            out[3 + lane] = (byte) result;
        }
        return matched;
    }

    // AA 시맨틱 Step의 기동 열거형. 미정 타입에 회전·원형교차로 각도를 추측하지 않는다.
    private static final byte[] STEP_HINT = {
        0,1,1,8,2,7,3,6,4,5,5,0,0,8,2,7,3,7,3,1,1,8,2,7,3,7,3,7,3,0,
        0,3,3,3,7,7,0,1,1,1,1,6,4,0,3,0,3,1,1,1,1
    };
    static int aaStepHint(int type, int turnSide, int roundaboutAngle) {
        return type >= 0 && type < STEP_HINT.length ? STEP_HINT[type] : 0;
    }

    private static final byte[] AA_ARROWS = {0, 1, 8, 2, 7, 3, 6, 4, 5, 5};

    public static int aaArrow(int shape) {
        return shape > 0 && shape < AA_ARROWS.length ? AA_ARROWS[shape] : 0;
    }

    /** Rust 비활성 시에도 같은 입력 형식을 사용한다. 각 행은 길이와 원래 방향 값들로 구성된다. */
    static boolean encodeAaFrame(byte[] rows, int type, boolean dim, boolean highlight, byte[] out) {
        if (rows == null || rows.length == 0 || rows.length > 16 * 17 || out.length != 81) return false;
        int count = 0, recommendations = 0;
        for (int pos = 0; pos < rows.length; ) {
            int n = rows[pos++] & 255;
            if (++count > 16 || n < 1 || n > 16 || n > rows.length - pos) return false;
            for (int end = pos + n; pos < end; pos++) {
                int token = rows[pos] & 255;
                int arrow = aaArrow(token & 15);
                if (arrow == 0 || token >= 0x30) return false;
                if (token >= 0x20) recommendations |= 1 << arrow;
            }
        }
        int hint = aaStepHint(type, 0, 0);
        if (hint == 0 && Integer.bitCount(recommendations) == 1)
            hint = Integer.numberOfTrailingZeros(recommendations);
        out[0] = (byte) 0xf1;
        out[1] = (byte) count;
        int pos = 0;
        for (int lane = 0; lane < count; lane++) {
            int n = rows[pos++], dirs = 0, colours = 0;
            for (int end = pos + n; pos < end; pos++) {
                int token = rows[pos];
                int arrow = aaArrow(token & 15);
                int colour = token >= 0x20 ? (highlight ? 2 : 1)
                        : token >= 0x10 && dim && recommendations != 0 ? 3 : 1;
                dirs |= 1 << arrow;
                colours = addColour(colours, arrow, colour);
            }
            if (Integer.bitCount(dirs) > 3
                    || !encodeDirections(out, lane, count, dirs, colours, hint, false)) return false;
        }
        return true;
    }

    /** 하위 바이트부터 차선별로 강조 세 비트와 item 1 상태+1 두 비트를 받는다. */
    static boolean encodeCpFrame(byte[] frame, long metadata, int hint) {
        if (frame.length < 43 || (frame[0] & 255) != 0xf1 || hint < 0 || hint > 8) return false;
        int count = frame[1] & 255;
        if (count < 1 || count > 8) return false;
        frame[2] = 0;
        for (int lane = 0; lane < count; lane++) {
            int at = 19 + lane * 3;
            int info = (int) (metadata >>> (8 * lane)) & 255;
            if (info > 31) return false;
            int raw = (info >>> 3) - 1;
            int marks = 0, dirs = 0, colours = 0;
            for (int j = 0; j < 3; j++)
                if (frame[at + j] != 0) marks |= info & (1 << j);
            for (int j = 0; j < 3; j++) {
                int arrow = frame[at + j] & 255;
                if (arrow == 0) continue;
                if (arrow > 8) return false;
                boolean marked = (marks & (1 << j)) != 0;
                int colour = raw == 0 || (raw > 0 && marks != 0 && !marked) ? 3 : raw == 2 && marked ? 2 : 1;
                dirs |= 1 << arrow;
                colours = addColour(colours, arrow, colour);
            }
            if (dirs == 0 || !encodeDirections(frame, lane, count, dirs, colours, hint, false)) return false;
        }
        return true;
    }
}
