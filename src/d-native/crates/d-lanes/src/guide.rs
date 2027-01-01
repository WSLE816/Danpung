// SPDX-License-Identifier: GPL-3.0-or-later
//! Exclusive ownership of the shared lane strip, local distance and
//! freshness. The publisher holds one checked record in each projection
//! process. Only a real lane send advances its cross-process lane clock.
mod label;
use super::property::legacy_owner;
use d_kitkat_rt::words::Record;

d_kitkat_rt::record!(Guide {
    // Slots 0..12 also feed the output hooks. The AA hold and last turn
    // time can be updated separately by the tunnel / AA receiver.
    live: bool,
    lanes: i32,
    shown: bool,
    meters: i32,
    distance: i32,
    ended: bool,
    displaced: bool,
    held: bool,
    last: i64,
    claimed: i64,
    // Slots 12..17 go to sys.danpung.{aa,cp}.
    lane_time: i64,
    turn: i32,
    side: i32,
    shape: i32,
    rich: bool,
    blocked: bool,
    rich_time: i64,
    count: i32,
    prior_peer: i64,
    owned: i64,
    known: bool
});

const CP: i32 = 1;
const DIFFERENT: i32 = 2;
const LABEL: i32 = 4;
const CLEAR_PENDING: i32 = 8;
const SET_PENDING: i32 = 16;
const STOCK: i32 = 32;
const LEGACY: i32 = 64;
const MAIN: i32 = 128;
const TUNNEL: i32 = 256;
// Input-only flag. A RETIRED reply needs a Java property write, then
// the original callback can resume without re-observing the peer.
const PREFLIGHT: i32 = 512;
const LABEL_MASK: i32 = LABEL | CLEAR_PENDING | SET_PENDING;

// The low three bits are a command on the existing Android/Binder queue.
const LABEL_SET: i32 = 1;
const LABEL_CLEAR: i32 = 2;
const FORCE_CLEAR: i32 = 3;
const LABEL_FLUSH: i32 = 4;
const LABEL_RELEASE: i32 = 5;
const PUBLISH: i32 = 8;
const FORCE: i32 = 16;
const HEART: i32 = 32;
const LOST: i32 = 64;
const RETIRED: i32 = 128;
const CLEAR_PREVIOUS: i32 = 256;
const NEW_SESSION: i32 = 512;
const EXPIRE_RICH: i32 = 1024;

impl Guide {
    fn clear_rich(&mut self) {
        self.rich = false;
        self.held = false;
        self.blocked = true;
        self.rich_time = 0;
        self.count = 0;
        self.side = 0;
        self.shape = 0;
        self.distance = -1;
    }
    fn stale(self, now: i64) -> bool {
        self.rich && !self.held && !(0..=15_000).contains(&now.saturating_sub(self.rich_time))
    }
    fn label(self, flags: i32, now: i64) -> i32 {
        if flags & CP != 0 || self.blocked || self.rich && (self.stale(now) || self.count == 0) {
            -1
        } else {
            self.distance
        }
    }
    fn legacy(&mut self, flags: i32, inputs: &[i32; 8]) {
        if flags & LEGACY != 0 {
            self.side = inputs[5];
            self.shape = inputs[6];
            self.distance = inputs[7];
        } else {
            let hint = legacy_owner(i64::from(self.turn));
            self.side = hint & 255;
            self.shape = hint >> 8;
            self.distance = self.meters;
        }
    }
    // A peer heartbeat must never steal a newer local write. On a time
    // tie an already-observed lane belongs to our claim; otherwise retire.
    fn retire(&mut self, force: bool, flags: i32, peer: i64) -> i32 {
        if self.displaced {
            return LABEL_RELEASE | RETIRED;
        }
        let had = self.live
            || self.lanes > 0
            || self.shown
            || self.lane_time > 0
            || self.rich
            || flags & LABEL_MASK != 0;
        let owned = self.owned.max(self.claimed);
        if (!force && !had) || peer <= 0 || peer < owned || peer == owned && peer == self.prior_peer
        {
            return 0;
        }
        self.displaced = true;
        self.live = false;
        self.lanes = 0;
        self.shown = false;
        self.clear_rich();
        LABEL_RELEASE | RETIRED | FORCE
    }
    fn begin(&mut self, peer: i64, now: i64) -> i32 {
        if self.ended || self.displaced && peer < 0 {
            self.ended = false;
            self.displaced = false;
            self.owned = 0;
            self.claimed = now;
            self.prior_peer = peer;
            NEW_SESSION
        } else {
            0
        }
    }
    fn claim(&mut self, f: i32, now: i64, peer: i64) -> i32 {
        let mut action = 0;
        if !self.displaced && (!self.live || f & DIFFERENT != 0) {
            self.prior_peer = peer;
            self.claimed = now;
            action = CLEAR_PREVIOUS;
        }
        self.live = !self.displaced;
        self.last = now;
        action
    }
    fn tbt(&mut self, now: i64, peer: i64, input: &[i32; 8]) -> i32 {
        let f = input[0];
        let mut plan = if self.live { PUBLISH } else { FORCE };
        self.turn = input[1];
        self.meters = input[2];
        if f & CP != 0 && self.meters >= 0 {
            self.known = true;
        }
        plan |= self.claim(f, now, peer);
        if f & CP == 0 && self.stale(now) {
            self.clear_rich();
            plan |= EXPIRE_RICH;
        }
        if f & CP != 0 || !(self.rich || self.blocked) {
            self.legacy(f, input);
        }
        plan | HEART | if self.shown { LABEL_SET } else { LABEL_FLUSH }
    }
    fn detailed(&mut self, now: i64, peer: i64, i: &[i32; 8]) -> i32 {
        let [flags, count, side, shape, distance, ..] = *i;
        if !(0..=16).contains(&count)
            || !(-1..=2).contains(&side)
            || !(-1..=8).contains(&shape)
            || distance < -1
        {
            self.clear_rich();
            return LABEL_CLEAR | FORCE;
        }
        let change = !self.live
            || !self.rich
            || self.count != count
            || self.side != side
            || self.shape != shape
            || (self.distance < 0) != (distance < 0);
        let claim = self.claim(flags, now, peer);
        self.rich = true;
        self.held = false;
        self.blocked = false;
        self.rich_time = now;
        self.count = count;
        self.side = side;
        self.shape = shape;
        self.distance = distance;
        let action = if self.shown { LABEL_SET } else { LABEL_FLUSH };
        claim | HEART | action | if change { FORCE } else { PUBLISH }
    }
    fn sent(&mut self, now: i64, peer: i64, input: &[i32; 8]) -> i32 {
        let f = input[0];
        let n = input[1];
        let shown = self.shown;
        let mut change = (n > 0) != shown || n != self.lanes;
        self.lanes = n;
        self.shown = n > 0;
        let mut action = LABEL_CLEAR;
        if self.shown {
            let reclaim =
                self.displaced || peer > 0 && peer >= self.owned && (self.owned > 0 || shown);
            change |= reclaim;
            self.prior_peer = peer;
            self.ended = false;
            self.displaced = false;
            self.live = true;
            self.last = now;
            self.lane_time = now;
            self.owned = now;
            if f & CP == 0 && !self.rich && self.blocked {
                self.blocked = false;
                self.legacy(f, input);
            }
            // iAP2 carries no per-lane distance. Clear any inherited
            // distance once, even when the local label was already off.
            if f & CP != 0 {
                if !shown || reclaim || f & DIFFERENT != 0 {
                    action = FORCE_CLEAR;
                }
            } else if !shown && self.label(f, now) < 0 && f & STOCK != 0 {
                action = FORCE_CLEAR;
            } else {
                action = LABEL_SET;
            }
        }
        action | if change { FORCE } else { PUBLISH }
    }
    fn end(&mut self, f: i32) -> i32 {
        let action = if self.displaced {
            LABEL_RELEASE
        } else if self.live || f & (LABEL | CLEAR_PENDING) != 0 {
            FORCE_CLEAR
        } else {
            LABEL_CLEAR
        };
        *self = Self {
            meters: -1,
            distance: -1,
            turn: -1,
            side: -1,
            shape: -1,
            ended: true,
            displaced: self.displaced,
            owned: self.owned,
            claimed: self.claimed,
            prior_peer: self.prior_peer,
            last: self.last,
            ..Self::default()
        };
        action | FORCE
    }
    fn tick(&mut self, f: i32, now: i64, hold: i64) -> i32 {
        let mut a = 0;
        if f & CP == 0 && self.stale(now) {
            self.clear_rich();
            a = LABEL_CLEAR | FORCE;
        }
        let limit = if f & MAIN != 0 { hold } else { 60_000 };
        if self.live && f & TUNNEL == 0 && !(0..=limit).contains(&now.saturating_sub(self.last)) {
            a |= LOST;
        }
        a
    }
}

#[inline(never)]
pub(super) fn prefer_aa(aa: i32, cp: i32, aa_at: i64, cp_at: i64) -> bool {
    match (aa > 0, cp > 0) {
        (true, false) => true,
        (false, true) => false,
        _ => aa_at >= cp_at,
    }
}

#[inline(never)]
pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    if op == 202 {return label::step(data,now,aux);}
    if op == 189 {
        return publish(data, now, aux);
    }
    if op == 106 && data.len() == 128 {
        data.copy_within(5..15, 15);
        return output(op, data.get_mut(..5)?, now, aux);
    }
    if matches!(op,105..=108 | 110) {
        return output(op, data, now, aux);
    }
    let (storage, tail) = data.split_first_chunk_mut::<27>()?;
    let (input, meters) = tail.split_first_chunk_mut::<8>()?;
    let [distance, revision] = meters else { return None; };
    let mut s = Guide::get(&mut storage.iter())?;
    let mut f = input[0];
    let mut session = 0;
    let mut retired = 0;
    // Until a property write is needed these decisions operate on a
    // single observation. Preserve the two revisions of a new session
    // followed by its first turn, even when their timestamps coincide.
    if matches!(op, 94..=96) && f & PREFLIGHT != 0 {
        if op != 96 {
            session = s.begin(aux, now);
            if session != 0 {
                *revision = revision.wrapping_add(1);
                f &= !LABEL_MASK;
            }
        }
        retired = s.retire(false, f, aux);
    }
    let action = match op {
        _ if retired != 0 => retired,
        94 => s.tbt(now, aux, input),
        95 => {
            let reset = s.live && !s.displaced && f & DIFFERENT == 0;
            let claim = s.claim(f, now, aux);
            s.clear_rich();
            claim | FORCE | HEART | if reset { FORCE_CLEAR } else { 0 }
        }
        96 => s.detailed(now, aux, input),
        97 => {
            s.clear_rich();
            LABEL_CLEAR | FORCE
        }
        98 => {
            let publish = (s.meters != -1 || s.distance != -1 || s.known)
                && s.live
                && !s.ended
                && !s.displaced;
            s.meters = -1;
            s.distance = -1;
            s.known = false;
            let off = if f & LABEL_MASK != 0 && !s.displaced {
                LABEL_CLEAR
            } else {
                0
            };
            off | if publish { FORCE } else { 0 }
        }
        99 => s.sent(now, aux, input),
        100 => PUBLISH | if !s.shown { LABEL_CLEAR } else { 0 },
        101 => s.end(f),
        102 | 103 => s.retire(op == 103, f, aux),
        104 => s.tick(f, now, aux),
        109 if s.live && now >= s.last => { s.last=now; 1 }
        109 | 111 => 0,
        _ => return None,
    };
    // A reentrant OEM distance callback may start another route on the
    // same cluster at exactly the same clock tick. Only mutations cancel a
    // pending output; inspecting the peer during a callback must not.
    if (retired == 0 && matches!(op, 94..=101)) || (op == 109 && action == 1)
        || action & (NEW_SESSION | LOST | FORCE) != 0 {
        *revision=revision.wrapping_add(1);
    }
    *distance = s.label(f, now);
    s.put(&mut storage.iter_mut())?;
    Some(session | action)
}

// Publish the same AA/CP row consumed by Navi. Compare numeric fields
// before formatting, and retain a body only after SystemProperties.set.
fn publish(v: &mut [i32], now: i64, flags: i64) -> Option<i32> {
    let (head, out) = v.split_first_chunk_mut::<30>()?;
    let (state, fields) = head.split_first_chunk_mut::<5>()?;
    let (body, rest) = fields.split_first_chunk_mut::<10>()?;
    let (previous, result) = rest.split_first_chunk_mut::<10>()?;
    let equal = state[1] != 0 && body.iter().zip(previous.iter()).all(|(a, b)| a == b);
    let mut next = *state;
    let plan = output(105, &mut next, now, (flags & 5) | (i64::from(equal) << 1))?;
    let bytes = if matches!(plan, 1 | 2) {
        let [live, n, label, meters, distance, lo, hi, turn, side, shape] = *body;
        let mut buf = [0; 91];
        let mut line = d_kitkat_rt::numeric_line::Line(&mut buf, 0);
        line.add(b"1;")?;
        line.long(now)?;
        line.field(b";", live)?;
        line.field(b";", n)?;
        line.add(b";")?;
        line.long(i64::from(hi) << 32 | i64::from(lo as u32))?;
        for field in [turn, meters, side, shape, distance, label, next[0]] {
            line.field(b";", field)?;
        }
        line.pack(out)?
    } else {
        0
    };
    *state = next;
    *result.first_mut()? = plan;
    Some(bytes)
}

// Output throttling commits only after the platform write returns.
// [0] next sequence, [1] checked, [2] denied, [3,4] last write.
// The comparison flags are invocation-local, outside the property.
fn output(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    let age = now.saturating_sub(aux);
    match op {
        105 | 106 => {
            let [seq, checked, denied, hi, lo] = v else {
                return None;
            };
            let written = i64::from(*hi) << 32 | i64::from(*lo as u32);
            let age = now.saturating_sub(written);
            if op == 106 {
                *hi = (now >> 32) as i32;
                *lo = now as i32;
                *checked = 1;
                *denied = i32::from(aux == 0);
                return Some(1);
            }
            if *denied == 1 {
                if (0..60_000).contains(&age) {
                    return Some(0);
                }
                *checked = 0;
                *denied = 0;
            }
            if aux & 1 == 0 {
                if aux & 2 != 0 {
                    return Some(0);
                }
                if written != 0 && (0..250).contains(&age) {
                    return Some(if aux & 4 == 0 { 250 } else { 0 });
                }
            }
            *seq = seq.wrapping_add(1) % 10_000;
            Some(if *checked == 1 { 1 } else { 2 })
        }
        107 => {
            let [flags] = v else { return None };
            Some(if *flags & 3 != 3 {
                1
            } else if *flags & 4 != 0 {
                0
            } else if (0..250).contains(&age) {
                2
            } else {
                1
            })
        }
        108 => Some(i32::from(aux == 0 || !(0..60_000).contains(&age))),
        // Never authorize a blank from a cached hint, or let a newer
        // empty heartbeat hide a fresh lane claim from the other phone.
        110 => {
            let [aa, cp] = v else {return None};
            Some(i32::from(prefer_aa(*aa, *cp, now, aux)))
        },
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn an_observed_peer_retires_before_the_new_turn_and_only_once() {
        for role in [0, CP] {
            for event in 94..=96 {
                let mut row = [0; 37];
                let epoch = i64::from(u32::MAX);
                row[27] = role;
                row[28] = 4;
                assert!(dispatch(99, &mut row, epoch, -1).is_some());
                let written = row;
                row[27] |= PREFLIGHT;
                assert_eq!(
                    dispatch(event, &mut row, epoch + 1, epoch + 1),
                    Some(RETIRED | LABEL_RELEASE | FORCE)
                );
                assert_eq!(&row[..3], &[0, 0, 0]);
                assert_eq!(row[14], written[14]);
                assert_eq!(row[36], written[36] + 1);
                let retired = row;
                assert_eq!(
                    dispatch(event, &mut row, epoch + 1, epoch + 1),
                    Some(RETIRED | LABEL_RELEASE)
                );
                assert_eq!(row, retired);
                row[27] = role;
                let applied = dispatch(event, &mut row, epoch + 1, epoch + 1).unwrap_or(-1);
                assert_eq!(applied & (NEW_SESSION | RETIRED), 0);
                assert_eq!(row[36], retired[36] + 1);
                assert_eq!(row[6], 1);
                assert_eq!(row[0], 0);
            }
        }
    }

    #[test]
    fn new_session_clears_old_labels_before_the_peer_check() {
        let mut row = [0; 37];
        row[5] = 1;
        row[27] = PREFLIGHT | LABEL_MASK;
        row[28] = 65;
        row[29] = 81;
        row[36] = i32::MAX;
        let flags = dispatch(94, &mut row, 50, 50).unwrap_or(-1);
        assert_eq!(flags & (NEW_SESSION | RETIRED), NEW_SESSION);
        assert_eq!(row[36], i32::MIN + 1);
        assert_eq!(row[3], 81);
        assert_eq!(row[14], 65);
        assert_eq!(row[6], 0);
        assert_eq!(dispatch(102, &mut row, 51, 50), Some(0));
        assert_eq!(dispatch(94, &mut row[..36], 51, 50), None);
    }

    #[test]
    fn a_new_claim_at_the_same_time_cancels_old_output() {
        let mut row = [0;37];
        assert_eq!(dispatch(109,&mut row,42,0),Some(0));
        assert_eq!(row[36],0);
        dispatch(95,&mut row,42,0).unwrap();
        let claim=row[36];
        dispatch(102,&mut row,42,-1).unwrap();
        dispatch(111,&mut row,42,-1).unwrap();
        assert_eq!(dispatch(109,&mut row,41,0),Some(0));
        assert_eq!(claim,row[36]);
        assert_eq!(dispatch(109,&mut row,42,0),Some(1));
        assert_ne!(claim,row[36]);
        let fresh=row[36];
        dispatch(94,&mut row,42,0).unwrap();
        assert_ne!(fresh,row[36]);
        assert_eq!(dispatch(111,&mut row[..36],42,0),None);
    }
    #[test]
    fn ownership_tracks_lanes_not_heartbeats() {
        let mut s = Guide::default();
        let aa = [0, 2, 0, 0, 0, 0, 0, 0];
        assert_eq!(s.retire(false, 0, 1000), 0);
        assert_eq!(s.sent(1000, 1000, &aa), LABEL_SET | FORCE);
        assert_eq!(s.retire(true, 0, 1000), 0);
        assert_eq!(s.retire(false, 0, 1001), LABEL_RELEASE | RETIRED | FORCE);
        assert_eq!(s.retire(false, 0, -1), LABEL_RELEASE | RETIRED);
        assert_eq!(s.begin(1001, 2000), 0);
        assert_eq!(s.begin(-1, 2001), NEW_SESSION);
        assert_eq!(s.sent(3000, -1, &aa), LABEL_SET | FORCE);
        assert_ne!(s.retire(true, 0, 3000) & RETIRED, 0);
    }
    #[test]
    fn dot_label_and_stale_hold() {
        let mut s = Guide::default();
        let data = [0, 2, 1, 3, 400, 0, 0, 0];
        s.detailed(100, -1, &data);
        assert_eq!(s.label(0, 15100), 400);
        assert_eq!(s.label(CP, 15100), -1);
        assert_eq!(s.label(0, 15101), -1);
        s.held = true;
        assert_eq!(s.label(0, 15101), 400);
        assert_eq!(s.tick(MAIN, 20000, 17000) & LOST, LOST);
        assert_eq!(s.tick(MAIN | TUNNEL, 20000, 17000) & LOST, 0);
    }
    #[test]
    fn complete_property_and_commit_order() {
        let mut row = [0; 128];
        row[5..15].copy_from_slice(&[1, 2, 1, 180, 225, 1, 1, 17, -1, 3]);
        let want = b"1;4294967300;1;2;4294967297;17;180;-1;3;225;1;1";
        let now = 0x1_0000_0004;
        assert_eq!(dispatch(189, &mut row, now, 0), Some(want.len() as i32));
        assert_eq!(row[25], 2);
        for (i, b) in want.iter().enumerate() {
            assert_eq!((row[30 + i / 4] >> ((i % 4) * 8)) as u8, *b);
        }
        // Repeating before ack must retry. A successful acknowledgment
        // prevents duplicate publication but permits an explicit heartbeat.
        assert!(dispatch(189, &mut row, now, 0).unwrap() > 0);
        assert_eq!(dispatch(106, &mut row, now, 1), Some(1));
        assert_eq!(dispatch(189, &mut row, now + 500, 0), Some(0));
        assert_eq!(row[25], 0);
        assert!(dispatch(189, &mut row, now + 500, 1).unwrap() > 0);
        row[10] = 2;
        assert_eq!(dispatch(189, &mut row, now + 3, 0), Some(0));
        assert_eq!(row[25], 250);
        row[5..15].fill(i32::MAX);
        let before = row;
        assert_eq!(dispatch(189, &mut row, now + 500, 1), None);
        assert_eq!(row, before);
    }
    #[test]
    fn publication_budget_and_label_retry() {
        let mut w = [0; 5];
        assert_eq!(output(105, &mut w, 100, 0), Some(2));
        assert_eq!(output(106, &mut w, 100, 1), Some(1));
        assert_eq!(output(105, &mut w, 349, 0), Some(250));
        assert_eq!(output(105, &mut w, 349, 4), Some(0));
        assert_eq!(output(105, &mut w, 350, 0), Some(1));
        assert_eq!(output(106, &mut w, 350, 0), Some(1));
        assert_eq!(output(105, &mut w, 60349, 1), Some(0));
        assert_eq!(output(105, &mut w, 60350, 1), Some(2));
        assert_eq!(output(107, &mut [7], 300, 51), Some(0));
        assert_eq!(output(107, &mut [3], 300, 51), Some(2));
        assert_eq!(output(107, &mut [3], 300, 50), Some(1));
        assert_eq!(output(107, &mut [3], 300, 301), Some(1));
    }
}
