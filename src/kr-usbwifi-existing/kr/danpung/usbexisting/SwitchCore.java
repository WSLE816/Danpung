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
        if (cp == null) return false;
        boolean different=cp.address.length()!=0 && !cp.address.equalsIgnoreCase(Peer.clean(freshAddress));
        return WirelessPolicy.decide(103,cp.type,cp.transfer,status,different?1:0,0,0)==1;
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
        // Inspect private strings locally. Only lengths, printability and
        // presence pass through JNI, never an address, serial or user number.
        private static final java.util.regex.Pattern NON_PRINTABLE = java.util.regex.Pattern.compile("[^!-~]");
        boolean wirelessPhone() { return fault(1)==0; }
        int fault(int base) {
            int bad=WirelessPolicy.bits(NON_PRINTABLE.matcher(address).find(),NON_PRINTABLE.matcher(serial).find());
            int reason=WirelessPolicy.decide(102,type,transfer,Integer.signum(user),bad,address.length(),serial.length());
            return reason<=0 ? reason : base+reason-1;
        }
        boolean identity(String otherAddress, String otherSerial) {
            return identity(address, serial, clean(otherAddress), clean(otherSerial));
        }

        static boolean identity(String a, String s, String otherAddress, String otherSerial) {
            int f = WirelessPolicy.bits(!a.isEmpty() && !otherAddress.isEmpty(), a.equalsIgnoreCase(otherAddress),
                    !s.isEmpty() && !otherSerial.isEmpty(), s.equals(otherSerial));
            return WirelessPolicy.decide(510, f, 0, 0, 0, 0, 0) == 1;
        }

        boolean comparable(String otherAddress, String otherSerial) {
            return WirelessPolicy.decide(648,2,WirelessPolicy.bits(!address.isEmpty(),!otherAddress.isEmpty(),
                    !serial.isEmpty(),!otherSerial.isEmpty()),0,0,0,0) == 1;
        }
        boolean same(Peer other) {
            return other != null && type == other.type && transfer == other.transfer && user == other.user
                    && identity(other.address, other.serial);
        }
        String messageText() {
            return WirelessPolicy.decide(648,1,serial.length(),0,0,0,0)==1 ? address+" "+serial : address;
        }
        static String clean(String value) {
            if (value == null) return "";
            return WirelessPolicy.decide(648,0,value.length(),"null".equals(value)?1:0,0,0,0)==0 ? "" : value;
        }
    }

    int generation;
    Peer target, previous;
    long selectedAt;
    Object queuedObject, originalObject;
    /** The tap named the slot's own phone while the other protocol also held a session. */
    boolean dual;
     
    Peer other;
    int otherEpoch;
    /** The AA session already connected at the explicit CP-to-AA tap. Only that epoch may be shown. */
    int resumeAaEpoch;
    String resumeAaTimer;
     
    boolean wiredCp, notReadyHold;
    // One numeric receipt, atomically replaced by Rust inside the PP monitor.
    // Peers, Android messages and timeout tokens stay with the caller.
    static final int QUEUED=32, ORIGINAL_PENDING=64, CONFIRMED=128, SCHEDULED=256,
            SPP_WAIT=512, ENDED_OTHER=1024, HELD=4096, ASKED_OTHER=8192, END_FIRST=16384;
    int flags;
    final int[] times = {0,0,0,0,0,0,0,0,0,0,-1};
    boolean has(int mask) { return (flags & mask) != 0; }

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
    boolean replaced(Peer peer, long now) { return alive(now) && WirelessPolicy.decide(649,1,1,target.type==peer.type?1:0,target.same(peer)?1:0,0,0)==1; }

    /** When stock last carried a pick out, -1 unknown. Its request record (lQ) keeps naming that phone even after the
     * switch failed. A session that began later was not ended for it. */
    long handedAt = -1L;
    boolean outdatedRequest(long sessionBegan) { return WirelessPolicy.decide(649,0,0,0,0,handedAt,sessionBegan)==1; }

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
    long time(int offset) {
        return ((long)times[offset+1]<<32)|(times[offset]&0xffffffffL);
    }
    boolean change(int event, boolean matched) {
        return change(event,matched,0,0);
    }
    boolean change(int event,boolean matched,long now,long prior) {
        int next=(int)WirelessPolicy.evaluate(68,event,flags,matched?1:0,times,now,prior);
        if (next < 0) return false;
        applyFlags(next);
        return true;
    }
    private void applyFlags(int next) {
        flags = next;
        if (!has(QUEUED)) queuedObject = null;
        if (!has(ORIGINAL_PENDING)) originalObject = null;
    }
    private void retire() {
        advance();
        target=previous=other=null;
        queuedObject=originalObject=null;
        selectedAt=0;resumeAaEpoch=0;resumeAaTimer=null;
        dual=wiredCp=notReadyHold=false;otherEpoch=0;
    }
    void cancel() {
        retire();
        change(14,true);
    }
    boolean select(Peer wanted, Peer current, int currentStatus, long now) {
        return select(0,wanted,current,currentStatus,null,0,now);
    }
    static boolean otherHolder(int mask, int type) {
        return WirelessPolicy.decide(104,type,mask,0,0,0,0)==1;
    }
    boolean select(int path,Peer wanted,Peer slot,int status,Peer holder,int epoch,long now) {
        if (path >= 2) status = 0;
        if (target != null) cancel();
        if (generation == 0) advance();
        if (path==0 ? reason(wanted,slot,status,now)!=0 : !accept(path,wanted,slot,holder,status,now)) return false;
        target=wanted;previous=slot;selectedAt=now;
        dual=path!=0;other=holder;otherEpoch=epoch;
        if(path<2)return true;
        wiredCp=path==3;
        return change(wiredCp?FIRST:CONFIRM,true,now,0);
    }
    boolean otherEnd(long now) {
        return change(ENDED,true,now,0);
    }
    /** Grant bounded execution time specifically for the single +1s handover after confirmed other end (#60). */
    void grantHandover(long now, long delayMs) {
        change(13,true,now,delayMs);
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

    int report(Peer peer,int status,boolean sameOther,long now) {
        int facts=WirelessPolicy.bits(target.same(peer),previous.same(peer),sameOther,dual,wiredCp,target.type==2);
        int reply=(int)WirelessPolicy.evaluate(68,15,flags,facts,times,now,status);
        if(reply<0)return -1;
        applyFlags(reply&32767);
        int action=(reply>>>15)&15;
        if(action==5)advance();
        if(action==7||action==8)retire();
        return reply>>>15;
    }
    boolean alive(long now) { return alive(target != null,flags,times,selectedAt,now); }
    static boolean alive(boolean present,int flags,int[] times,long selectedAt,long now) {
        return WirelessPolicy.evaluate(356,0,flags,present?1:0,times,selectedAt,now)==1;
    }
    boolean reserveEnd(Peer ended,int status,Peer request,int user,long now,Object token,boolean stock) {
        if(!alive(now))return false;
        int facts=WirelessPolicy.bits(previous.same(ended),status==4,target.same(request),target.user==user,
                stock,previous.type==1,target.type==2,dual);
        int next=(int)WirelessPolicy.evaluate(68,16,flags,facts,times,now,0);
        if(next<0)return false;
        applyFlags(next);
        if(stock)originalObject=token;
        else { queuedObject=token;notReadyHold=true; }
        return true;
    }
    boolean mayRetry(String address, String serial, long now) {
        boolean match = target!=null && target.identity(address,serial);
        return WirelessPolicy.evaluate(356,3,flags,match?1:0,times,selectedAt,now)==1;
    }
    boolean markQueued(Object object, long now) {
        if (!alive(now) || !change(QUEUE, object != null)) return false;
        queuedObject = object; return true;
    }
    boolean takeQueued(int token, Object object, long now) {
        return alive(now) && change(TAKE,generation==token && queuedObject==object,now,0);
    }
    /** 0 idle, 1 selected, 2 target ended, 3 queued, 4 other ending, 5 connecting after the other END, 6 SPP wait. */
    int phase() {
        return (int)WirelessPolicy.evaluate(356,1,flags,target==null?0:1,times,0,0);
    }
    int targetType() { return target == null ? 0 : target.type; }
}
