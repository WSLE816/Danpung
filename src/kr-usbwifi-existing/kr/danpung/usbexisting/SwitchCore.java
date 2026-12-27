package kr.danpung.usbexisting;

/** Own bounded state only. Identity strings are transient matching inputs, never diagnostics. */
final class SwitchCore {
     
    // Public replay constants. Executable delays and budgets come from d-wireless.
    static final long RETRY_DELAY_MS = 500L;
    static final int MAX_GENERATION = 99999999;
     
    static final long OTHER_END_MS = 8000L;
     
    static final long TICKET_MAX_MS = 10000L;
     
    static final long SPP_WAIT_MS = 130000L;
     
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
        boolean wireless = cp != null && cp.type == 1 && cp.transfer == 1 && status == 3;
        boolean paired = cp != null && freshAddress != null && freshAt >= 0 && cp.address.length() != 0
                && cp.address.equalsIgnoreCase(Peer.clean(freshAddress));
        int facts = (switching ? 1 : 0) | (aa != null && aa.type == 2 && aa.transfer == 1 && aaWhy == 0 ? 2 : 0)
                | (aa != null && cp != null && aa.identity(cp.address, "") ? 4 : 0);
        return WirelessPolicy.decide(3, wireless ? 1 : 0, paired ? 1 : 0, facts, aaMask, now - freshAt, aaGpm);
    }

    /**
     * Whether a freshTakeover verdict spends the one-shot arm. The phone's first status 3 decides: ended (0), a user
     * selection (3), the same phone (5), or no AA holder to end (4) all spend it, so an AA that starts later is never
     * ended by a status re-report. Only a transient holders/AA read failure (live why 3 or 11) keeps it.
     */
    static boolean freshArmSpent(int why, int aaWhy) {
        return WirelessPolicy.decide(43, why, aaWhy, 0, 0, 0, 0) == 1;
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
        return WirelessPolicy.decide(42, parked.address.equalsIgnoreCase(Peer.clean(bondAddress)) ? 1 : 0,
                1, 0, 0, bondAt - parkedAt, 0) == 1;
    }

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

    // These three identities stay inside PP and survive cancellation of the numeric ticket.
    private Peer latest, prior, earlier;
    private long lastTapAt;
    void remember(Peer peer, Peer slot, long now) {
        if (!peer.wirelessPhone()) return;
        if (latest == null) earlier = slot != null && slot.wirelessPhone() ? slot : null;
        else if (prior != null) earlier = prior;
        prior = latest; latest = peer; lastTapAt = now;
    }
    void forget() { latest = prior = earlier = null; lastTapAt = 0; }
    void forget(String address, String serial) {
        if (latest != null && latest.identity(address, serial)) latest = null;
        if (prior != null && prior.identity(address, serial)) prior = null;
        if (earlier != null && earlier.identity(address, serial)) earlier = null;
    }
    boolean requireEvidence(Peer peer, boolean spp, long now) {
        boolean recent = peer.same(latest) || peer.same(prior) || peer.same(earlier);
        return WirelessPolicy.decide(54, recent?1:0, prior!=null?1:0, spp?1:0,
                target!=null?1:0, now-lastTapAt, 0) != 0;
    }

    /** A pick still under way named another phone of this protocol: a connected report of {@code peer} may be a late one. */
    boolean replaced(Peer peer, long now) { return alive(now) && target.type == peer.type && !target.same(peer); }

    /** When stock last carried a pick out, -1 unknown. Its request record (lQ) keeps naming that phone even after the
     * switch failed. A session that began later was not ended for it. */
    long handedAt = -1L;
    boolean outdatedRequest(long sessionBegan) { return handedAt >= 0 && sessionBegan > handedAt; }

    static int nextEpoch(int value) {
        return Math.max(0, WirelessPolicy.decide(48, value, 0, 0, 0, 0, 0));
    }
    void advance() { generation = nextEpoch(generation); }
    static int delay(int kind, int protocol, long age) {
        return WirelessPolicy.decide(51, kind, protocol, 0, 0, age, 0);
    }
    static int handover(int protocol) { return delay(1, protocol, 0); }

    // The reducer owns the numeric reservation. Java retains only matching message references.
    static final int CONFIRM=1, QUEUE=2, TAKE=3, ORIGINAL=4, CONSUME=5, SPP=6,
            ENDED=7, REACTIVATE=8, HOLD=9, ASK=10, ROLLBACK=11, FIRST=12;
    boolean change(int event, boolean matched) {
        int state = attempts | (queued?32:0) | (originalPending?64:0) | (confirmed?128:0)
                | (hadSchedule?256:0) | (sppWait?512:0) | (otherEnded?1024:0) | (rearmed?2048:0)
                | (held?4096:0) | (otherAsked?8192:0) | (endFirst?16384:0);
        int next = WirelessPolicy.decide(49, event, state, matched?1:0, 0, 0, 0);
        if (next < 0) return false;
        attempts = next & 31;
        queued = (next & 32) != 0;
        originalPending = (next & 64) != 0;
        confirmed = (next & 128) != 0;
        hadSchedule = (next & 256) != 0;
        sppWait = (next & 512) != 0;
        otherEnded = (next & 1024) != 0;
        rearmed = (next & 2048) != 0;
        held = (next & 4096) != 0;
        otherAsked = (next & 8192) != 0;
        endFirst = (next & 16384) != 0;
        if (!queued) queuedObject = null;
        if (!originalPending) originalObject = null;
        return true;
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
        if (generation == 0) advance();
        if (reason(wanted, current, currentStatus, now) != 0) return false;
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
        if (generation == 0) advance();
        if (!accept(1, wanted, current, holder, currentStatus, now)) return false;
        target = wanted; previous = current; selectedAt = now; dual = true; other = holder; otherEpoch = epoch; return true;
    }
     
    boolean selectEmpty(Peer wanted, Peer current, Peer holder, int epoch, long now) {
        if (target != null) cancel();
        if (generation == 0) advance();
        if (!accept(2, wanted, current, holder, 0, now)) return false;
        target = wanted; previous = current; selectedAt = now; dual = true; other = holder; otherEpoch = epoch;
        deadline = now + delay(2, 0, 0); return change(CONFIRM, true);
    }
     
    boolean selectWiredCp(Peer wanted, Peer current, Peer holder, long now) {
        if (target != null) cancel();
        if (generation == 0) advance();
        if (!accept(3, wanted, current, holder, 0, now)) return false;
        target = wanted; previous = current; selectedAt = now; dual = true; other = holder; otherEpoch = 0;
        wiredCp = true; deadline = now + delay(2, 0, 0);
        return change(FIRST, true);
    }
     
    boolean otherEnd(long now) {
        boolean already = rearmed;
        if (!change(ENDED, true)) return false;
        otherEndedAt = now;
        if (!already && rearmed) deadline = Math.max(deadline, now + delay(2, 0, 0));
        return true;
    }
    /** Revive waiting for the same CarPlay holder to actually end when it reactivates before AA handover (#45). */
    void reactivateOther() {
        if (change(REACTIVATE, true)) { otherEndedAt = 0; handoverDeadline = 0; }
    }
    /** Grant bounded execution time specifically for the single +1s handover after confirmed other end (#60). */
    void grantHandover(long now, long delayMs) {
        int duration = delay(5, 0, delayMs);
        if (duration < 0) return;
        long end = now + duration;
        if (end > handoverDeadline) handoverDeadline = end;
        if (end > deadline) deadline = end;
    }
    /** Diagnostic reason for select(), condition by condition in its order. 0 = select() accepts. Pure. */
    static int reason(Peer wanted, Peer current, int currentStatus, long now) {
        if (wanted == null) return 1;
        if (current == null) return 2;
        int relation = wanted.user != current.user ? 0 : wanted.same(current) ? 1 : 2;
        return WirelessPolicy.decide(1, wanted.fault(4), current.fault(8), relation, currentStatus, now, 0);
    }

    private static boolean accept(int path, Peer wanted, Peer slot, Peer held, int status, long now) {
        if (wanted == null || slot == null || held == null) return false;
        int flags = (wanted.wirelessPhone()?1:0) | (held.user==wanted.user?2:0)
                | (held.wirelessPhone()?4:0) | (held.type!=wanted.type?8:0)
                | (slot.wirelessPhone()?16:0) | (wanted.same(slot)?32:0)
                | (held.type==1 && held.transfer==0?64:0);
        return WirelessPolicy.decide(46, path, flags, slot.type, status, now, 0) == 1;
    }

    int transition(Peer peer, int status, boolean sameOther) {
        int state = (dual?1:0) | (endFirst?2:0) | (otherAsked?4:0) | (otherEnded?8:0) | (hadSchedule?16:0);
        int relation = (target.same(peer)?1:0) | (previous.same(peer)?2:0) | (sameOther?4:0);
        return WirelessPolicy.decide(5, status, state, relation, 0, 0, 0);
    }
    boolean alive(long now) { return alive(target != null, selectedAt, hadSchedule, deadline, sppWait, sppWaitAt, handoverDeadline, now); }
    /** Shared with the helper's captured ticket so both read the same bounds. */
    static boolean alive(boolean present, long selectedAt, boolean hadSchedule, long deadline, boolean sppWait, long sppWaitAt, long now) {
        return alive(present, selectedAt, hadSchedule, deadline, sppWait, sppWaitAt, 0L, now);
    }
    static boolean alive(boolean present, long selectedAt, boolean hadSchedule, long deadline, boolean sppWait, long sppWaitAt, long handoverDeadline, long now) {
        return present && WirelessPolicy.decide(2, hadSchedule?1:0, sppWait?1:0,
                handoverDeadline>0 && now<=handoverDeadline?1:0, 0, now-selectedAt,
                sppWait?now-sppWaitAt:deadline-now) == 1;
    }
    boolean confirmScheduled(Peer ended, int status, Peer requested, long now) {
        boolean already = hadSchedule;
        if (!alive(now) || !change(CONFIRM, status == 4 && previous.same(ended) && target.same(requested))) return false;
        if (!already) deadline = now + delay(2, 0, 0);
        return true;
    }
    boolean mayRetry(String address, String serial, long now) {
        return alive(now) && hadSchedule && confirmed && target.identity(address, serial)
                && WirelessPolicy.decide(58, attempts, 0, 0, 0, 0, 0) == 1;
    }
    boolean markQueued(Object object, long now) {
        if (!alive(now) || !change(QUEUE, object != null)) return false;
        queuedObject = object; return true;
    }
    boolean takeQueued(int token, Object object, long now) {
        if (!alive(now) || !change(TAKE, generation == token && queuedObject == object)) return false;
        handoverDeadline = 0L; return true;
    }
    /** 0 idle, 1 selected, 2 target ended, 3 queued, 4 other ending, 5 connecting after the other END, 6 SPP wait. */
    int phase() {
        if (target == null) return 0;
        return WirelessPolicy.decide(7, 1 | (confirmed?2:0) | (queued?4:0) | (otherAsked?8:0)
                | (otherEnded?16:0) | (sppWait?32:0), 0, 0, 0, 0, 0);
    }
    int targetType() { return target == null ? 0 : target.type; }
}
