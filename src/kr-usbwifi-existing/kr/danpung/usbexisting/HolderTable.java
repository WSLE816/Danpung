package kr.danpung.usbexisting;

final class HolderTable {
    static final class Entry {
        final SwitchCore.Peer peer;
        final int status, epoch;
        final long since, seen;
        Entry(SwitchCore.Peer peer, int status, int epoch, long since, long seen) {
            this.peer = peer; this.status = status; this.epoch = epoch; this.since = since; this.seen = seen;
        }
    }
    /** Change kinds for the conntable line: 0 none, 1 set or refreshed epoch, 2 cleared by its END, 3 END of another phone. */
    static final int NONE = 0, SET = 1, CLEARED = 2, MISMATCH = 3;

    private Entry cp, aa;
    private int epochs;
    /** Per protocol: when our end of that protocol was last issued and which holder epoch it belonged to. */
    private long cpAskedAt = -1L, aaAskedAt = -1L;
    private int cpAskedEpoch, aaAskedEpoch;

    Entry get(int type) { return type == 1 ? cp : type == 2 ? aa : null; }
    private void put(int type, Entry value) { if (type == 1) cp = value; else if (type == 2) aa = value; }
    private int nextEpoch() { epochs = SwitchCore.nextEpoch(epochs); return epochs; }

    /** One real status callback. Status 2/3 records the holder; only an empty entry or another identity starts a new
     * epoch. A status 2/3 of the phone the entry already names is a re-report of the same live session (stock
     * "Connect Status re-update"): a new session of it first clears the entry with its END (0/1/4), so it keeps the
     * epoch. 0/1/4 clears the entry only when it names the same phone. */
    int report(SwitchCore.Peer peer, int status, long now) {
        if (peer == null || !peer.wirelessPhone()) return NONE;
        Entry old = get(peer.type);
        int action = WirelessPolicy.decide(4, status, old == null ? 0 : 1,
                old != null && old.peer.same(peer) ? 1 : 0, 0, 0, 0);
        if (action < 0) { clear(); return NONE; } // observations across a disabled interval cannot prove continuity
        if (action == 1 || action == 2) {
            if (action == 2) {
                put(peer.type, new Entry(status == 3 ? peer : old.peer, status, old.epoch, old.since, now));
                return old.status == status ? NONE : SET;
            }
            put(peer.type, new Entry(peer, status, nextEpoch(), now, now));
            return SET;
        }
        if (action == 4) return MISMATCH;
        if (action == 3) {
            put(peer.type, null); return CLEARED;
        }
        return NONE;
    }
    /** A PP database removal of that phone; true when an entry was dropped. */
    boolean removed(String address, String serial) {
        boolean any = false;
        if (cp != null && cp.peer.identity(address, serial)) { cp = null; any = true; }
        if (aa != null && aa.peer.identity(address, serial)) { aa = null; any = true; }
        return any;
    }
    /** The OEM mask says this protocol holds nothing any more: drop the entry, but only the one that was checked. */
    boolean stale(int type, Entry checked) {
        if (checked == null || get(type) != checked) return false;
        put(type, null); return true;
    }
    void clear() { cp = null; aa = null; cpAskedAt = -1L; aaAskedAt = -1L; cpAskedEpoch = 0; aaAskedEpoch = 0; }
    boolean mayAsk(int type, long now) {
        Entry cur = get(type);
        return mayAsk(type, cur == null ? 0 : cur.epoch, now);
    }
    boolean mayAsk(int type, int epoch, long now) {
        long at = type == 1 ? cpAskedAt : type == 2 ? aaAskedAt : -1L;
        int askedEp = type == 1 ? cpAskedEpoch : type == 2 ? aaAskedEpoch : 0;
        return WirelessPolicy.decide(41, askedEp, epoch, 0, 0, at, now) == 1;
    }
    void asked(int type, long now) {
        Entry cur = get(type);
        asked(type, cur == null ? 0 : cur.epoch, now);
    }
    void asked(int type, int epoch, long now) {
        if (type == 1) { cpAskedAt = now; cpAskedEpoch = epoch; }
        else if (type == 2) { aaAskedAt = now; aaAskedEpoch = epoch; }
    }
    int askedEpoch(int type) { return type == 1 ? cpAskedEpoch : type == 2 ? aaAskedEpoch : 0; }
    void rollbackAsked(int type, long expectedAt, int expectedEpoch, long prevAt, int prevEpoch) {
        if (type == 1 && cpAskedAt == expectedAt && cpAskedEpoch == expectedEpoch) {
            cpAskedAt = prevAt; cpAskedEpoch = prevEpoch;
        } else if (type == 2 && aaAskedAt == expectedAt && aaAskedEpoch == expectedEpoch) {
            aaAskedAt = prevAt; aaAskedEpoch = prevEpoch;
        }
    }

    long askedAt(int type) { return type == 1 ? cpAskedAt : type == 2 ? aaAskedAt : -1L; }
}
