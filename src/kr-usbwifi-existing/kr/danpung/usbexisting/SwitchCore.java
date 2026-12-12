package kr.danpung.usbexisting;

/** Own bounded state only. Identity strings are transient matching inputs, never diagnostics. */
final class SwitchCore {
     
    static final long WAIT_END_MS = 10000L;
     
    static final long RETRY_WINDOW_MS = 10000L;
    static final long RETRY_DELAY_MS = 500L;
    static final int MAX_ATTEMPTS = 20;
    static final int MAX_GENERATION = 99999999;
     
    static final long OTHER_END_MS = 8000L;
     
    static final long TICKET_MAX_MS = 10000L;
     
    static final long SPP_WAIT_MS = 130000L;
     
    static final long AA_AFTER_CP_END_MS = 1000L;
    static final long CP_AFTER_AA_END_MS = 20L;
     
    static final long END_SLACK_MS = 50L;
     
    static final long SPP_RETRY_DELAY_MS = 3500L;
    /** 0.9.7-r5: how long a pairing the user just completed (BOND_BONDING -> BOND_BONDED) may take over live AA. */
    static final long FRESH_BOND_MS = 90000L;

    /**
     * 0.9.7-r5 fresh-bond takeover. The CarPlay phone the user paired just now reached connect status 3 while another
     * phone's wireless AA still holds the projection: end that AA once through the same disconnectPP the explicit
     * tap's aaFirst end uses. Returns 0 to end the AA, otherwise the first unmet condition:
     * 1 not a wireless CarPlay status 3, 2 no fresh bond of this phone inside FRESH_BOND_MS, 3 a user selection
     * (switch ticket) already owns the handover, 4 no verified live wireless AA holder (live why != 0, or
     * holders/GPM not AA), 5 the AA holder is the same phone.
     */
    static int freshTakeover(Peer cp, int status, String freshAddress, long freshAt, long now, boolean switching,
                             Peer aa, int aaWhy, int aaMask, int aaGpm) {
        if (cp == null || cp.type != 1 || cp.transfer != 1 || status != 3) return 1;
        long age = now - freshAt;
        if (freshAddress == null || freshAt < 0 || age < 0 || age > FRESH_BOND_MS
                || cp.address.length() == 0 || !cp.address.equalsIgnoreCase(Peer.clean(freshAddress))) return 2;
        if (switching) return 3;
        if (aa == null || aa.type != 2 || aa.transfer != 1 || aaWhy != 0 || aaMask < 0 || (aaMask & 2) == 0
                || aaGpm != 6) return 4;
        if (aa.identity(cp.address, "")) return 5;
        return 0;
    }

    /**
     * Whether a freshTakeover verdict spends the one-shot arm. The phone's first status 3 decides: ended (0), a user
     * selection (3), the same phone (5), or no AA holder to end (4) all spend it, so an AA that starts later is never
     * ended by a status re-report. Only a transient holders/AA read failure (live why 3 or 11) keeps it.
     */
    static boolean freshArmSpent(int why, int aaWhy) {
        if (why == 0 || why == 3 || why == 5) return true;
        if (why != 4) return false;
        return aaWhy != 3 && aaWhy != 11;
    }

    /** R2 P1-1B: how long a wireless CarPlay status 3 waits for its own BONDING -> BONDED broadcast to arrive. */
    static final long FRESH_ORDER_MS = 10000L;

    /**
     * A wireless CarPlay status 3 that finds no fresh bond of its own phone is parked: HKMC_DiPO's status can reach
     * PhoneProjection before the ACTION_BOND_STATE_CHANGED broadcast of the pairing that started it.
     */
    static boolean parkEarlyCp(Peer cp, int status, String freshAddress) {
        if (cp == null || cp.type != 1 || cp.transfer != 1 || status != 3 || cp.address.length() == 0) return false;
        return freshAddress == null || !cp.address.equalsIgnoreCase(Peer.clean(freshAddress));
    }

    /**
     * The bond side of the reversed order: a BONDING -> BONDED of {@code bondAddress} at {@code bondAt} names the phone
     * whose status 3 was parked at {@code parkedAt}, no later than FRESH_ORDER_MS after it. Any later status of that
     * phone unparks it first, so a parked entry is always its latest status. A phone bonded before never passes
     * BONDING, and a status older than the window (a later session of an already paired phone) never matches.
     * The class lock already orders the two arrivals; {@code bondAt} is read before that lock, so a bond stamped a
     * little before the parked status (both events at once) still matches.
     */
    static boolean freshLateBond(Peer parked, long parkedAt, String bondAddress, long bondAt) {
        if (parked == null || parkedAt < 0 || bondAddress == null || parked.address.length() == 0) return false;
        long gap = bondAt - parkedAt;
        return gap <= FRESH_ORDER_MS && gap >= -FRESH_ORDER_MS
                && parked.address.equalsIgnoreCase(Peer.clean(bondAddress));
    }
    static final long SPP_DEFER_MS = 1000L;
    static final long SPP_RETRY_WINDOW_MS = 12000L;
    static final int MAX_SPP_RETRIES = 2;
    static final int MAX_SPP_DEFERRALS = 4;

    static final class Peer {
        final String address, serial;
        final int type, transfer, user;
        Peer(String address, String serial, int type, int transfer, int user) {
            this.address = clean(address); this.serial = clean(serial);
            this.type = type; this.transfer = transfer; this.user = user;
        }
        boolean wirelessPhone() {
            return (type == 1 || type == 2) && transfer == 1 && user >= 0
                    && token(address, 64, false) && token(serial, 256, true);
        }
        /** First failed wirelessPhone() condition as base + 0..3 (type, transfer, user, token); 0 when none fails. */
        int fault(int base) {
            if (type != 1 && type != 2) return base;
            if (transfer != 1) return base + 1;
            if (user < 0) return base + 2;
            return token(address, 64, false) && token(serial, 256, true) ? 0 : base + 3;
        }
        private static boolean token(String value, int bound, boolean empty) {
            if (value.length() > bound || !empty && value.length() == 0) return false;
            for (int i = 0; i < value.length(); i++) if (value.charAt(i) <= 32 || value.charAt(i) >= 127) return false;
            return true;
        }
        boolean identity(String otherAddress, String otherSerial) {
            String a = clean(otherAddress), s = clean(otherSerial);
            if (address.length() != 0 && a.length() != 0 && !address.equalsIgnoreCase(a)) return false;
            if (serial.length() != 0 && s.length() != 0 && !serial.equals(s)) return false;
            return address.length() != 0 && a.length() != 0 && address.equalsIgnoreCase(a)
                    || serial.length() != 0 && s.length() != 0 && serial.equals(s);
        }
        /** True when identity() has at least one field present on both sides to decide on. */
        boolean comparable(String otherAddress, String otherSerial) {
            return address.length() != 0 && otherAddress.length() != 0 || serial.length() != 0 && otherSerial.length() != 0;
        }
        boolean same(Peer other) {
            return other != null && type == other.type && transfer == other.transfer && user == other.user
                    && identity(other.address, other.serial);
        }
        String messageText() { return serial.length() == 0 ? address : address + " " + serial; }
        static String clean(String value) { return value == null || "null".equals(value) ? "" : value; }
    }

    int generation;
    Peer target, previous;
    long selectedAt, deadline;
    int attempts;
    boolean confirmed, hadSchedule, queued;
    Object queuedObject;
    boolean originalPending;
    Object originalObject;
    /** The tap named the slot's own phone while the other protocol also held a session. */
    boolean dual;
     
    Peer other;
    int otherEpoch;
    /** The AA session already connected at the explicit CP-to-AA tap. Only that epoch may be shown. */
    int resumeAaEpoch;
    String resumeAaTimer;
     
    boolean endFirst, held, wiredCp, notReadyHold;
     
    boolean otherAsked, otherEnded, rearmed;
    long otherAskedAt, otherEndedAt;
    /** Dedicated execution deadline granted only to the single +1s handover after confirmed other end (#60). */
    long handoverDeadline;

    int otherWhy = -1;

    boolean sppWait;
    long sppWaitAt;

    void advance() {
        generation = generation < 1 || generation >= MAX_GENERATION ? 1 : generation + 1;
    }
    void cancel() {
        advance();
        target = null; previous = null; confirmed = false; hadSchedule = false;
        queued = false; queuedObject = null; attempts = 0;
        selectedAt = 0; deadline = 0;
        originalPending=false;originalObject=null;
        resumeAaEpoch=0;resumeAaTimer=null;
        dual=false;other=null;otherEpoch=0;otherAsked=false;otherEnded=false;rearmed=false;otherAskedAt=0;otherEndedAt=0;
        handoverDeadline=0;
        otherWhy=-1;sppWait=false;sppWaitAt=0;
        endFirst=false;held=false;wiredCp=false;notReadyHold=false;
    }
    boolean select(Peer wanted, Peer current, int currentStatus, long now) {
        if (target != null) cancel();
        if (generation == 0) generation = 1;
        if (wanted == null || current == null || !wanted.wirelessPhone() || !current.wirelessPhone()
                || wanted.user != current.user || wanted.same(current)
                || currentStatus != 2 && currentStatus != 3 || now < 0) return false;
        target = wanted; previous = current; selectedAt = now; return true;
    }
    /** Live holders from the OEM's own checks: 1 CarPlay, 2 Android Auto. True when the one the tap did not name also holds a session. */
    static boolean otherHolder(int mask, int type) {
        return mask >= 0 && (type == 1 && (mask & 2) != 0 || type == 2 && (mask & 1) != 0);
    }
    /** select() for the single slot behind a two-holder set. g() is the connect request (a disconnect arrives as what=1, without g),
     * so the phone stays wanted after the OEM ends it. The end of the other holder follows from the busy path, once. */
    boolean selectDual(Peer wanted, Peer current, int currentStatus, Peer holder, int epoch, long now) {
        if (target != null) cancel();
        if (generation == 0) generation = 1;
        if (wanted == null || current == null || !wanted.wirelessPhone() || !current.wirelessPhone()
                || wanted.user != current.user || !wanted.same(current)
                || currentStatus != 2 && currentStatus != 3 || now < 0
                || holder == null || !holder.wirelessPhone() || holder.type == wanted.type || holder.user != wanted.user) return false;
        target = wanted; previous = current; selectedAt = now; dual = true; other = holder; otherEpoch = epoch; return true;
    }
     
    boolean selectEmpty(Peer wanted, Peer current, Peer holder, int epoch, long now) {
        if (target != null) cancel();
        if (generation == 0) generation = 1;
        if (wanted == null || current == null || !wanted.wirelessPhone() || current.type != 0 || now < 0
                || holder == null || !holder.wirelessPhone() || holder.type == wanted.type || holder.user != wanted.user) return false;
        target = wanted; previous = current; selectedAt = now; dual = true; other = holder; otherEpoch = epoch;
        hadSchedule = true; confirmed = true; deadline = now + RETRY_WINDOW_MS; return true;
    }
     
    boolean selectWiredCp(Peer wanted, Peer current, Peer holder, long now) {
        if (target != null) cancel();
        if (generation == 0) generation = 1;
        if (wanted == null || current == null || !wanted.wirelessPhone() || now < 0
                || holder == null || holder.type != 1 || holder.transfer != 0 || holder.user != wanted.user) return false;
        target = wanted; previous = current; selectedAt = now; dual = true; other = holder; otherEpoch = 0;
        endFirst = true; wiredCp = true; hadSchedule = true; confirmed = true; deadline = now + RETRY_WINDOW_MS;
        return true;
    }
     
    void otherEnd(long now) {
        otherEnded = true; otherEndedAt = now;
        if (!rearmed && hadSchedule) { rearmed = true; if (now + RETRY_WINDOW_MS > deadline) deadline = now + RETRY_WINDOW_MS; }
    }
    /** Revive waiting for the same CarPlay holder to actually end when it reactivates before AA handover (#45). */
    void reactivateOther() {
        otherEnded = false; otherEndedAt = 0; held = false; handoverDeadline = 0; attempts = 0;
    }
    /** Grant bounded execution time specifically for the single +1s handover after confirmed other end (#60). */
    void grantHandover(long now, long delayMs) {
        long end = now + delayMs + 1000L;
        if (end > handoverDeadline) handoverDeadline = end;
        if (end > deadline) deadline = end;
    }
    /** Diagnostic reason for select(), condition by condition in its order. 0 = select() accepts. Pure. */
    static int reason(Peer wanted, Peer current, int currentStatus, long now) {
        if (wanted == null) return 1;
        if (current == null) return 2;
        int fault = wanted.fault(4);
        if (fault == 0) fault = current.fault(8);
        if (fault != 0) return fault;
        if (wanted.user != current.user) return 12;
        if (wanted.same(current)) return 13;
        if (currentStatus != 2 && currentStatus != 3) return 14;
        return now < 0 ? 15 : 0;
    }
    boolean alive(long now) { return alive(target != null, selectedAt, hadSchedule, deadline, sppWait, sppWaitAt, handoverDeadline, now); }
    /** Shared with the helper's captured ticket so both read the same bounds. */
    static boolean alive(boolean present, long selectedAt, boolean hadSchedule, long deadline, boolean sppWait, long sppWaitAt, long now) {
        return alive(present, selectedAt, hadSchedule, deadline, sppWait, sppWaitAt, 0L, now);
    }
    static boolean alive(boolean present, long selectedAt, boolean hadSchedule, long deadline, boolean sppWait, long sppWaitAt, long handoverDeadline, long now) {
        if (!present || now < selectedAt) return false;
        if (sppWait) return now >= sppWaitAt && now - sppWaitAt <= SPP_WAIT_MS;
        if (handoverDeadline > 0L && now <= handoverDeadline) return true;
        if (now - selectedAt > TICKET_MAX_MS) return false;
        return hadSchedule ? now <= deadline : now - selectedAt <= WAIT_END_MS;
    }
    boolean confirmScheduled(Peer ended, int status, Peer requested, long now) {
        if (!alive(now) || status != 4 || !previous.same(ended) || !target.same(requested)) return false;
        if (!hadSchedule) { hadSchedule = true; deadline = now + RETRY_WINDOW_MS; }
        confirmed = true; return true;
    }
    boolean mayRetry(String address, String serial, long now) {
        return alive(now) && hadSchedule && confirmed && target.identity(address, serial)
                && attempts < MAX_ATTEMPTS;
    }
    boolean markQueued(Object object, long now) {
        if (!alive(now) || !confirmed || queued || originalPending || attempts >= MAX_ATTEMPTS || object == null) return false;
        attempts++; queued = true; queuedObject = object; return true;
    }
    boolean takeQueued(int token, Object object, long now) {
        if (!alive(now) || !confirmed || !queued || originalPending || generation != token || queuedObject != object) return false;
        queued = false; queuedObject = null; handoverDeadline = 0L; return true;
    }
    /** 0 idle, 1 selected, 2 target ended, 3 queued, 4 other ending, 5 connecting after the other END, 6 SPP wait. */
    int phase() {
        return target == null ? 0 : sppWait ? 6 : otherEnded ? 5 : otherAsked ? 4 : queued ? 3 : confirmed ? 2 : 1;
    }
    int targetType() { return target == null ? 0 : target.type; }
}
