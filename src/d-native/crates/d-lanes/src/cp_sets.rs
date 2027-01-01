// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay 0x5204 sets are bound to 0x5201 route indices. A set arriving
//! without an index belongs to the *next* route packet, even if only the
//! distance changes. Only the Binder owner remains a Java object.
use d_kitkat_rt::{record, words::Record};

const STORED: i32 = 0;
const APPLY: i32 = 1;
const SEND: i32 = 2;
const CLEAR: i32 = 3;
const END: i32 = 4;
const REJECT: i32 = 6;
const LATE: i32 = 8;
const RETRY_BLANK: i32 = 9;
// Positive versions identify byte-form rows. The legacy grouped frame
// lives only in the OEM call; it has no reusable raw slot.
const GROUPED: i32 = -1;
const INVALIDATE: i32 = 1;
const NEW_EPOCH: i32 = 2;
const WITHDRAW_HINT: i32 = 4;
const RETIRE_OWNER: i32 = 8;
const REPLACED: i32 = 16;
const SAME_CLUSTER: i32 = 32;
const WAIT_MS: i64 = 1000;
const FAILED: i32 = i32::MIN;
type Io = [i32; 10];

record!(Slot {
    tag: i32,
    index: i32,
    temporary: bool,
    count: i32,
    at: i64,
    hint: i32,
});

record!(Route {
    ready: bool,
    state: i32,
    current: i32,
    total: i32,
    shown: i32,
    seen: bool,
    dirty: bool,
    step: i32,
    step_at: i64,
    due: bool,
    generation: i32,
    displayed: i32,
    applied: i32,
    previous: i32,
    slots: [Slot; 8],
});

fn hint(bound: i32, linked: i32, arrow: i32) -> i32 {
    if bound >= 0 && bound == linked && (1..=8).contains(&arrow) {
        arrow
    } else {
        0
    }
}

// A physical cluster send may re-enter Java before returning. Only the
// original in-flight request may update its receipt. Route and delivery
// live in the same 96-word snapshot under the CpLaneSet monitor.
record!(Delivery {
    serial: i32,
    action: i32,
    tag: i32,
    pending: i32,
    bound: i32,
    blanked: bool,
    guide_off: bool,
    occupied: bool,
    direct_peer: i64,
    pending_peer: i64,
});

fn new_claim(before: i64, after: i64) -> bool {
    // A disappearing peer and a TBT-only update do not take the strip.
    after > 0 && after != before
}

impl Delivery {
    fn advance(&mut self) {
        self.serial = if self.serial == i32::MAX {
            1
        } else {
            self.serial.wrapping_add(1)
        };
        self.action = 0;
        self.tag = 0;
    }
    fn presented(&mut self) {
        self.advance();
        self.pending = 0;
        self.blanked = false;
        self.guide_off = false;
        self.occupied = true;
    }
    fn bind(&mut self, owners: i32) -> i32 {
        // Equality facts refer to weak Android owner references. A cleared
        // WeakReference is different from standalone operation (null owner).
        if owners & 1 == 0 {
            self.pending = 0;
            self.blanked = false;
        }
        if owners & 2 == 0 {
            self.occupied = false;
        }
        i32::from(self.pending != 0) | i32::from(self.occupied) << 1
    }
    fn prepare(&mut self, io: &mut Io, action: i32) -> i32 {
        let cleared = self.blanked || self.guide_off;
        if io[9] & NEW_EPOCH != 0 {
            self.advance();
            if self.pending != 0 || self.occupied {
                self.pending = CLEAR;
                self.bound = -1;
                self.blanked = cleared;
            }
        }
        if action == SEND {
            self.advance();
            self.action = SEND;
            self.tag = io[3];
            return SEND;
        }
        match action {
            END | CLEAR => {
                self.pending = action;
                self.bound = if action == END { -1 } else { io[1] };
                self.blanked = if action == END {
                    cleared
                } else {
                    self.guide_off
                };
            }
            RETRY_BLANK if self.pending != 0 => {}
            _ => return action,
        }
        self.advance();
        self.action = self.pending;
        io[1] = self.bound;
        self.pending
    }
    // Fold the outcome into the follow-up effects only after verifying the
    // receipt. Low nibble: diagnostic action. Upper flags: arm replay,
    // discard replay, clear the lane count, or end the guide if still owned.
    fn effects(&self, outcome: i32) -> Option<i32> {
        match (self.action, outcome) {
            (SEND | CLEAR | END, 3) => Some(self.action | if self.action == SEND { 16 } else { 0 }),
            (SEND, 2) => Some(9 | 32 | 64),
            (SEND | CLEAR | END, 0 | 2) | (CLEAR | END, 4) => Some(9),
            (SEND, 8) => Some(10),
            (CLEAR, 8) => Some(10 | 32 | 64),
            (END, 8) => Some(10 | 32 | 128),
            _ => None,
        }
    }
    fn settle(&mut self, route: &mut Route, ticket: i32, outcome: i32) -> i32 {
        if self.serial != ticket || self.action == 0 || !(0..16).contains(&outcome) {
            return 0;
        }
        let sent = outcome & 1 != 0;
        let attempted = outcome & 2 != 0;
        let superseded = outcome & 4 != 0;
        let missing = outcome & 8 != 0;
        if self.action == SEND {
            if sent {
                self.presented();
            } else {
                route.acknowledge(SEND, self.tag);
                self.guide_off |= attempted;
                self.advance();
            }
        } else {
            if sent || superseded {
                self.pending = 0;
                self.occupied = false;
                self.blanked = false;
                self.guide_off = false;
            } else if attempted || missing {
                self.blanked = true;
                self.guide_off = true;
            }
            self.advance();
        }
        1
    }
}

// Each output word contains the original low byte and the Android cluster
// byte in bits 8..15. Preserve all 81 bytes, including the zero-filled tail.
pub(crate) fn frame(packet: &mut [i32]) -> Option<i32> {
    let packet = <&mut [i32; 81]>::try_from(packet).ok()?;
    let n = usize::try_from(packet[2])
        .ok()
        .filter(|n| (1..=8).contains(n))?;
    let mut original = [0u8; 81];
    original[0] = 0xf1;
    original[1] = n as u8;
    let mut columns = [[0; 8]; 4];
    for (i, row) in packet
        .get(4..)?
        .as_chunks::<4>()
        .0
        .iter()
        .take(n)
        .enumerate()
    {
        let &[status, a, b, c] = row;
        for (col, &v) in columns.iter_mut().zip(row) {
            *col.get_mut(i)? = v;
        }
        *original.get_mut(3usize.wrapping_add(i))? = status as u8;
        let offset = 19usize.wrapping_add(3usize.wrapping_mul(i));
        for (dst, src) in original.get_mut(offset..)?.iter_mut().zip([a, b, c]) {
            *dst = src as u8;
        }
    }
    let [status, a, b, c] = &columns;
    let mut shown = original;
    let result = super::lanes::compose(&mut shown, status, [a, b, c]);
    if result < 0 {
        return None;
    }
    if result != 0 {
        shown.fill(0);
        shown[0] = 0xf1;
    }
    for ((word, raw), visible) in packet.iter_mut().zip(original).zip(shown) {
        *word = i32::from(raw) | (i32::from(visible) << 8);
    }
    Some(result)
}

impl Slot {
    fn select(&mut self, pos: usize, io: &mut Io) {
        if self.hint < 0 {
            self.hint = hint(self.index, io[5], io[6]);
        }
        io[0] = pos as i32;
        io[1] = self.index;
        io[2] = self.count;
        io[3] = self.tag;
        io[4] = self.hint;
    }
}

impl Route {
    fn fresh(generation: i32) -> Self {
        Self {
            ready: true,
            state: -1,
            current: -1,
            total: -1,
            shown: -1,
            step: -1,
            generation,
            previous: generation,
            ..Self::default()
        }
    }

    fn find(&self, index: i32) -> Option<usize> {
        self.slots
            .iter()
            .position(|s| s.tag != 0 && s.index == index)
    }

    fn active(&self) -> bool {
        self.seen && (1..=3).contains(&self.state) && self.shown == 1 && self.current >= 0
    }

    fn visible(&self) -> Option<usize> {
        if self.active() {
            self.find(self.current)
        } else {
            None
        }
    }

    fn store(&mut self, io: &mut Io, now: i64) -> Option<i32> {
        let [received, count, why, can_apply, ..] = *io;
        let bound = if (0..=65535).contains(&received) {
            received
        } else {
            -1
        };
        io[8] = why;
        // 0x5204 has no route generation. Before the very first 0x5201
        // it may be prefetched, but after a route end the same index
        // could belong to either trip. Wait for explicit guidance.
        if self.state == 0 {
            return Some(LATE);
        }
        if why != 0 {
            // A malformed indexed replacement invalidates the older set at
            // that index only. Unreadable indices must not retire any set.
            if bound >= 0 {
                for s in &mut self.slots {
                    if s.index == bound || (self.current == bound && s.index < 0) {
                        *s = Slot::default();
                    }
                }
                self.dirty |= self.current == bound;
            }
            return Some(REJECT);
        }
        if !(0..=8).contains(&count) {
            return None;
        }
        if bound >= 0 && self.seen && self.state != 0 && bound < self.current {
            return Some(LATE);
        }
        let Some(pos) = self
            .find(bound)
            .or_else(|| self.slots.iter().position(|s| s.tag == 0))
        else {
            io[8] = 13; // WHY_FULL
            return Some(REJECT);
        };
        self.generation = if self.generation >= 0x3fff_ffff {
            1
        } else {
            self.generation.wrapping_add(1)
        };
        let slot = self.slots.get_mut(pos)?;
        *slot = Slot {
            tag: self.generation,
            index: bound,
            temporary: bound < 0,
            count,
            at: now,
            hint: -1,
        };
        io[0] = pos as i32;
        io[1] = bound;
        if can_apply == 1 && count > 0 && self.visible() == Some(pos) {
            self.slots.get_mut(pos)?.select(pos, io);
            self.displayed = self.generation;
            self.applied = self.generation;
            self.dirty = false;
            return Some(APPLY);
        }
        self.dirty |= bound < 0 || bound == self.current;
        Some(STORED)
    }

    fn reconcile(
        &mut self,
        moved: bool,
        shrunk: bool,
        back: bool,
        before: i32,
        due: bool,
    ) -> Option<()> {
        for slot in &mut self.slots {
            if slot.tag == 0 {
                continue;
            }
            let index = slot.index;
            let retired = index >= 0
                && (moved && (index < self.current || slot.temporary)
                    || shrunk && index >= self.total
                    || back && slot.tag <= before);
            let expired = due
                && (index < 0 || index == self.current)
                && self.step_at.saturating_sub(slot.at) > WAIT_MS;
            if retired || expired {
                *slot = Slot::default();
            }
        }
        if due {
            self.due = false;
        }
        if self.current < 0 {
            return Some(());
        }
        if let Some(pending) = self.find(-1) {
            if let Some(other) = self.find(self.current) {
                if self.slots.get(other)?.tag > self.slots.get(pending)?.tag {
                    *self.slots.get_mut(pending)? = Slot::default();
                    return Some(());
                }
                *self.slots.get_mut(other)? = Slot::default();
            }
            self.slots.get_mut(pending)?.index = self.current;
        }
        Some(())
    }

    fn route(&mut self, io: &mut Io, now: i64) -> Option<i32> {
        let field = |value, old| if value == FAILED { old } else { value };
        let state = field(io[0], self.state);
        // End is authoritative even when it omits current/shown. Neither
        // late lane-only deltas nor a sparse restart may inherit them.
        // Delivery (including one owed physical blank) lives separately.
        if state == 0 {
            let pending = io[7] & 1 != 0;
            if self.state == 0 {
                io[9] = WITHDRAW_HINT;
                return Some(if pending { RETRY_BLANK } else { STORED });
            }
            let had = self.displayed != 0 || io[7] & 3 != 0;
            io[9] = INVALIDATE | NEW_EPOCH | WITHDRAW_HINT;
            *self = Self {
                seen: true,
                state: 0,
                ..Self::fresh(self.generation)
            };
            return Some(if had { END } else { STORED });
        }
        let current = field(io[1], self.current);
        let total = field(io[2], self.total);
        let shown = field(io[3], self.shown);
        let step = field(io[4], self.step);
        let pending = io[7] & 1 != 0;
        let occupied = io[7] & 2 != 0;
        io[9] = 0;
        if self.step >= 0 && step >= 0 && step != self.step {
            self.step_at = now;
            self.due = true;
        }
        self.step = step;
        let due = self.due && !(0..WAIT_MS).contains(&now.saturating_sub(self.step_at));
        let before = self.previous;
        self.previous = self.generation;
        let moved = current != self.current;
        if self.seen
            && !moved
            && state == self.state
            && total == self.total
            && shown == self.shown
            && !self.dirty
            && !due
        {
            return Some(if pending { RETRY_BLANK } else { STORED });
        }
        let back = self.seen && self.state != 0 && current >= 0 && current < self.current;
        let restarted = self.seen && self.state == 0 && state != 0;
        let shrunk = total != self.total && total >= 0;
        if self.seen && moved || back || restarted {
            io[9] |= INVALIDATE;
        }
        self.seen = true;
        self.dirty = false;
        self.state = state;
        self.current = current;
        self.total = total;
        self.shown = shown;
        if restarted || back {
            io[9] |= NEW_EPOCH;
        }
        self.reconcile(moved, shrunk, back, before, due)?;
        io[1] = -1;
        if let Some(pos) = self.visible() {
            let slot = self.slots.get_mut(pos)?;
            io[1] = slot.index;
            if slot.count > 0 {
                if self.displayed == slot.tag {
                    return Some(STORED);
                }
                self.displayed = slot.tag;
                self.applied = 0;
                slot.at = now;
                slot.select(pos, io);
                return Some(SEND);
            }
        }
        if self.displayed == GROUPED && self.active() && !moved && self.find(self.current).is_none() {
            return Some(STORED);
        }
        if self.displayed == 0 {
            if pending || (restarted || back) && occupied {
                return Some(RETRY_BLANK);
            }
            if !occupied {
                return Some(STORED);
            }
        }
        self.displayed = 0;
        self.applied = 0;
        Some(CLEAR)
    }

    fn shown(&self, io: &mut Io) -> Option<i32> {
        let Some(pos) = self.visible() else {
            return Some(0);
        };
        let slot = self.slots.get(pos)?;
        if self.displayed != slot.tag || slot.count <= 0 {
            return Some(0);
        }
        io[0] = pos as i32;
        io[1] = slot.index;
        io[2] = slot.count;
        Some(
            if self.due && self.step_at.saturating_sub(slot.at) > WAIT_MS {
                2
            } else {
                1
            },
        )
    }

    fn acknowledge(&mut self, event: i32, generation: i32) -> i32 {
        match event {
            APPLY if self.applied != 0 && self.displayed == self.applied => {
                self.displayed = 0;
                self.applied = 0;
                self.dirty = true;
                return 1;
            }
            SEND if self.displayed == generation => {
                self.displayed = 0;
                self.dirty = true;
            }
            _ => (),
        }
        0
    }
}

// The caller captures an identity before any OEM getters, then commits
// under the table monitor. A nested 5201, 5204 or disconnect may already
// have replaced it. Never mutate the table or arm/retire the DSO on a
// stale read. Bit 1 permits direct apply or starts the route, bit 2 ends it.
fn admit(operation: i64, state: i64, facts: &[i32]) -> Option<i32> {
    match (operation, facts) {
        (_, [0, ..]) => Some(0),
        (73, [1, owned @ 0..=1, live @ 0..=1]) => {
            Some(1 | (i32::from(state == 0 && (*owned == 0 || *live == 1)) << 1))
        }
        (74, [1]) => Some(match state {
            1 => 3,
            0 => 5,
            _ => 1,
        }),
        _ => None,
    }
}

pub(crate) fn dispatch(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    if op == 194 {
        return admit(now, aux, data);
    }
    if op == 78 {
        let &[bound, linked, arrow] = &*data else {
            return None;
        };
        return Some(hint(bound, linked, arrow));
    }
    if data.len() != 96 {
        return None;
    }
    let (io, state) = data.split_first_chunk_mut::<10>()?;
    let (state, result) = state.split_at_mut_checked(84)?;
    let [roles, ticket] = result else { return None };
    let mut src = state.iter();
    let mut r = Route::get(&mut src)?;
    let mut delivery = Delivery::get(&mut src)?;
    if !r.ready {
        r = Route::fresh(0);
        delivery = Delivery::default();
    }
    // During APPLY, words 0/1 carry the other projection's last actual
    // lane delivery, not its periodic heartbeat or the time of this callback.
    let peer = (i64::from(io[1]) << 32) | i64::from(io[0] as u32);
    let action = match op {
        73 => {
            let action = r.store(io, now)?;
            if action == APPLY {
                delivery.presented();
            }
            action
        }
        74 => {
            let swapped = io[7] & REPLACED != 0;
            if swapped {
                // A reused selector does not identify the sender. Keep a
                // physical blank only for the very same output endpoint.
                let blank = io[7] & SAME_CLUSTER != 0
                    && (delivery.occupied || delivery.pending != 0 || r.displayed != 0);
                delivery.advance();
                delivery = Delivery {
                    serial: delivery.serial,
                    occupied: blank,
                    ..Delivery::default()
                };
                r = Route::fresh(r.generation);
                io[7] = if blank { 2 } else { 0 };
            }
            io[7] = delivery.bind(io[7]);
            let action = r.route(io, now)?;
            if swapped {
                io[9] |= RETIRE_OWNER;
            }
            delivery.prepare(io, action)
        }
        75 => return r.shown(io),
        76 => {
            let changed = r.acknowledge(now as i32, aux as i32);
            if changed == 1 {
                delivery.occupied = false;
            }
            changed
        }
        // DiPO allocates new status and arrow arrays per invocation.
        // Only the matching optimistic APPLY may be committed or withdrawn.
        // Return 1 to retire its drawing, 2 to proceed, 4 to consume the
        // one-shot identity. A later abort can never erase another APPLY.
        // Phases -1 preflight, 0 veto/exception, 1 submit, 2 returned.
        // Slots have positive tags in 1..=0x3fff_ffff. The sign of the
        // pending tag distinguishes an in-flight call from preparation.
        // The OEM grouped path lacks a byte-form slot. The same session,
        // route, target cluster and array must survive the stock call.
        // Never retire an overlapping prepared byte-form packet on veto.
        195 if (-1..=2).contains(&now) && (4..8).contains(&aux) => {
            if now == 0 {
                return Some(2);
            }
            if aux != 7 || !r.active() || (now > 0 && new_claim(delivery.direct_peer,peer)) {
                return Some(0);
            }
            if now == -1 { delivery.direct_peer = peer; }
            if now == 2 {
                delivery.presented();
                r.applied = 0;
                r.displayed = GROUPED;
                for slot in &mut r.slots {
                    if slot.index == r.current || slot.index < 0 {
                        *slot = Slot::default();
                    }
                }
            }
            2
        }
        195 if (-1..=2).contains(&now) && (0..4).contains(&aux) => {
            if aux & 1 == 0 || r.applied == 0 || r.displayed != r.applied.saturating_abs() {
                return Some(0);
            }
            let visible = r
                .visible()
                .and_then(|i| r.slots.get(i))
                .is_some_and(|s| s.tag == r.displayed);
            if aux & 2 == 0 || now == 0 || !visible || (now > 0 && new_claim(delivery.pending_peer,peer)) {
                r.applied = r.displayed;
                r.acknowledge(APPLY, 0);
                delivery.occupied = false;
                5
            } else {
                match (now, r.applied > 0) {
                    (-1, true) => { delivery.pending_peer = peer; 2 }
                    (1, true) => {
                        r.applied = r.applied.saturating_neg();
                        2
                    }
                    (2, false) => {
                        r.applied = 0;
                        6
                    }
                    _ => 0,
                }
            }
        }
        77 => {
            let had = r.seen
                || r.displayed != 0
                || r.slots.iter().any(|s| s.tag != 0)
                || delivery.pending != 0
                || delivery.occupied;
            r = Route::fresh(r.generation);
            delivery.advance();
            delivery = Delivery {
                serial: delivery.serial,
                ..Delivery::default()
            };
            i32::from(had)
        }
        118 => {
            let ticket = i32::try_from(now).ok()?;
            let outcome = i32::try_from(aux).ok()?;
            if delivery.serial != ticket || delivery.action == 0 {
                return Some(0);
            }
            // 35/51 carry an observed write, the before/after peer times,
            // and whether the target was replaced within the Binder call.
            let outcome = if matches!(outcome, 35 | 51) {
                let after = (i64::from(io[3]) << 32) | i64::from(io[2] as u32);
                if outcome == 35 && !new_claim(peer, after) { 3 }
                else if delivery.action == SEND { 2 } else { 4 }
            } else { outcome };
            io[8] = delivery.effects(outcome)?;
            delivery.settle(&mut r, ticket, outcome)
        }
        _ => return None,
    };
    io[6] = r.current;
    io[7] = r.slots.iter().filter(|s| s.tag != 0).count() as i32;
    let mut dst = state.iter_mut();
    r.put(&mut dst)?;
    delivery.put(&mut dst)?;
    *roles = i32::from(delivery.pending != 0)
        | (i32::from(delivery.occupied) << 1)
        | (i32::from(delivery.blanked || delivery.guide_off) << 2);
    *ticket = delivery.serial;
    Some(action)
}

#[cfg(test)]
mod tests {
    use super::*;
    const T: i64 = 0x1_0000_0123;

    fn step(data: &mut [i32; 96], op: i32, now: i64, row: &[i32]) -> Option<i32> {
        data[..10].fill(0);
        data[..row.len()].copy_from_slice(row);
        dispatch(op, data, now, 0)
    }

    #[test]
    fn replacement_revokes_prior_receipt_and_preserves_only_a_proven_blank() {
        for shared in [0,SAME_CLUSTER] {
            for active in [0,1] {
                for returned in [false,true] {
                    let mut w = [0; 96];
                    assert_eq!(step(&mut w,73,T,&[0,2]),Some(STORED));
                    assert_eq!(step(&mut w,74,T,&[1,0,2,1]),Some(SEND));
                    let old = i64::from(w[95]);
                    if returned {
                        assert_eq!(dispatch(118,&mut w,old,3),Some(1));
                        assert_eq!(w[8],16 | SEND);
                    }
                    let expected = if shared==0 { STORED } else if active==0 { END } else { CLEAR };
                    assert_eq!(step(&mut w,74,T,&[active,0,2,1,0,0,0,REPLACED|shared]),Some(expected));
                    assert_ne!(w[9] & RETIRE_OWNER,0);
                    assert_eq!(dispatch(118,&mut w,old,3),Some(0));
                    assert_eq!(dispatch(75,&mut w,0,0),Some(0));
                }
            }
        }
    }
    #[test]
    fn outcomes_are_one_shot_and_malformed_combinations_have_no_effects() {
        for act in [SEND,CLEAR,END] {
            let delivery = Delivery { action:act, ..Delivery::default() };
            for outcome in -1..=16 {
                let flags = delivery.effects(outcome);
                assert_eq!(flags.is_some(),matches!(outcome,0|2|3|8) || (outcome==4 && act!=SEND));
                if let Some(bits) = flags {
                    assert_eq!(bits&16 != 0,act==SEND && outcome==3);
                    assert_eq!(bits&32 != 0,act==SEND && outcome==2 || act!=SEND && outcome==8);
                    assert_eq!(bits&64 != 0,act==SEND && outcome==2 || act==CLEAR && outcome==8);
                    assert_eq!(bits&128 != 0,act==END && outcome==8);
                }
            }
        }
    }
    #[test]
    fn a_peer_heartbeat_or_release_does_not_take_over_a_lane_strip() {
        for old in [-1i64,0,300,4294967296] {
            for new in [-1i64,0,300,400,4294967296] {
                for changed in [false,true] {
                    let mut v=[0;96];
                    assert_eq!(step(&mut v,73,T,&[0,1,0,0]),Some(STORED));
                    assert_eq!(step(&mut v,74,T,&[1,0,2,1]),Some(SEND));
                    let ticket=v[95];
                    v[..4].copy_from_slice(&[old as i32,(old>>32) as i32,new as i32,(new>>32) as i32]);
                    let value=if changed {51} else {35};
                    assert_eq!(dispatch(118,&mut v,i64::from(ticket),value),Some(1));
                    let claim = !changed && (new<=0 || old==new);
                    assert_eq!(v[8]&16!=0,claim);
                    assert_eq!(dispatch(75,&mut v,0,0),Some(i32::from(claim)));
                    assert_eq!(dispatch(118,&mut v,i64::from(ticket),value),Some(0));
                }
            }
        }
    }

    #[test]
    fn only_current_reads_change_coverage_or_session_lifetime() {
        for why in [0, 1, 11, 15] {
            for owned in [0, 1] {
                for live in [0, 1] {
                    assert_eq!(admit(73, why, &[0, owned, live]), Some(0));
                    let apply = why == 0 && (owned == 0 || live == 1);
                    assert_eq!(
                        admit(73, why, &[1, owned, live]),
                        Some(if apply { 3 } else { 1 })
                    );
                }
            }
        }
        for (state, plan) in [(0, 5), (1, 3), (-1, 1), (2, 1)] {
            assert_eq!(admit(74, state, &[0]), Some(0));
            assert_eq!(admit(74, state, &[1]), Some(plan));
        }
        assert_eq!(admit(74, 1, &[2]), None);
    }

    #[test]
    fn only_the_current_array_owns_the_optimistic_apply() {
        let mut w = [0; 96];
        assert_eq!(step(&mut w, 74, T, &[1, 0, 2, 1]), Some(STORED));
        assert_eq!(step(&mut w, 73, T, &[0, 1, 0, 1]), Some(APPLY));
        for phase in [-1, 0, 1] {
            assert_eq!(dispatch(195, &mut w, phase, 2), Some(0));
        }
        assert_eq!(dispatch(195, &mut w, -1, 3), Some(2));
        assert_eq!(dispatch(195, &mut w, 2, 3), Some(0));
        assert_eq!(dispatch(195, &mut w, 1, 3), Some(2));
        assert_eq!(dispatch(195, &mut w, 1, 3), Some(0));
        assert_eq!(dispatch(195, &mut w, 2, 3), Some(6));
        assert_eq!(dispatch(195, &mut w, 2, 3), Some(0));
        assert_eq!(dispatch(195, &mut w, 0, 3), Some(0));
        assert_eq!(dispatch(75, &mut w, 0, 0), Some(1));
        for (phase, flags) in [(-1, 1), (0, 3), (1, 1)] {
            assert_eq!(step(&mut w, 73, T, &[0, 1, 0, 1]), Some(APPLY));
            assert_eq!(dispatch(195, &mut w, phase, flags), Some(5));
            assert_eq!(dispatch(75, &mut w, 0, 0), Some(0));
            assert_eq!(step(&mut w, 74, T, &[1, 0, 2, 1]), Some(SEND));
        }
    }

    #[test]
    fn direct_group_replaces_older_byte_form_without_replaying_it() {
        let mut data = [0; 96];
        let row = [1, 2, 4, 1, 4, 0, 0, 3];
        assert_eq!(step(&mut data, 74, T, &row), Some(STORED));
        assert_eq!(step(&mut data, 73, T, &[2, 1, 0, 1]), Some(APPLY));
        for phase in [-1, 1, 2] {
            for flags in 4..7 {
                assert_eq!(dispatch(195, &mut data, phase, flags), Some(0));
            }
            assert_eq!(dispatch(195, &mut data, phase, 7), Some(2));
        }
        assert_eq!(dispatch(75, &mut data, 0, 0), Some(0));
        let mut changed = row;
        changed[2] = 5;
        assert_eq!(step(&mut data, 74, T + 1, &changed), Some(STORED));
        changed[3] = 0;
        assert_eq!(step(&mut data, 74, T + 2, &changed), Some(CLEAR));
        let ticket = data[95];
        assert_eq!(dispatch(118, &mut data, ticket as i64, 3), Some(1));
        assert_eq!(step(&mut data, 74, T + 3, &row), Some(STORED));
    }

    #[test]
    fn ended_route_never_supplies_lanes_to_the_next_guidance() {
        for recv in [0, 2, -1] {
            let mut data = [0; 96];
            let start = [1, 2, 3, 1, 1, 0, 0, 3];
            let end = [0, FAILED, FAILED, FAILED, FAILED, 0, 0, 3];
            assert_eq!(step(&mut data, 73, T, &[2, 2]), Some(STORED));
            assert_eq!(step(&mut data, 74, T, &start), Some(SEND));
            assert_eq!(step(&mut data, 74, T + 1, &end), Some(END));
            let ticket = data[95];
            assert_eq!(dispatch(118, &mut data, ticket as i64, 3), Some(1));
            assert_eq!(step(&mut data, 73, T + 2, &[recv, 2]), Some(LATE));
            assert_eq!(data[7], 0);
            assert_eq!(step(&mut data, 74, T + 3, &start), Some(STORED));
            assert_eq!(step(&mut data, 73, T + 4, &[2, 2, 0, 1]), Some(APPLY));
        }
    }

    #[test]
    fn returning_send_cannot_settle_a_new_blank() {
        let mut data = [0; 96];
        let end = [0, 0, 2, 0, -1, 0, 0, 3];
        assert_eq!(step(&mut data, 73, T, &[0, 1]), Some(STORED));
        assert_eq!(
            step(&mut data, 74, T, &[1, 0, 2, 1, 1, 0, 0, 3]),
            Some(SEND)
        );
        let old = data[95];
        assert_eq!(step(&mut data, 74, T + 1, &end), Some(END));
        let blank = data[95];
        assert_ne!(old, blank);
        assert_eq!(dispatch(118, &mut data, blank as i64, 8), Some(1));
        assert_eq!(dispatch(118, &mut data, old as i64, 3), Some(0));
        assert_eq!(step(&mut data, 74, T + 2, &end), Some(END));
        let renewed = data[95];
        assert_ne!(renewed, blank);
        assert_eq!(dispatch(118, &mut data, renewed as i64, 3), Some(1));
        assert_eq!(dispatch(118, &mut data, renewed as i64, 3), Some(0));
        assert_eq!(step(&mut data, 74, T + 3, &end), Some(STORED));
    }
    #[test]
    fn delivery_with_invalid_count_or_storage_never_commits() {
        for n in [-1, 0, 9, i32::MAX] {
            let mut row = [0; 81];
            row[2] = n;
            let copy = row;
            assert_eq!(frame(&mut row), None);
            assert_eq!(row, copy);
        }
        assert_eq!(frame(&mut [0; 80]), None);
        let mut row = [0; 81];
        row[2] = 8;
        row[4] = 0x30001;
        assert_eq!(frame(&mut row), Some(8));
        assert_eq!(row[0], 0xf1f1);
        assert_eq!(row[1], 8);
        assert!(row[1..].iter().all(|byte| *byte <= 255));
    }

    #[test]
    fn unbound_waits_and_failed_send_retries_only_current_set() {
        let mut data = [0; 96];
        assert_eq!(step(&mut data, 73, T, &[-1, 3, 0, 1]), Some(STORED));
        let current = [1, 2, 5, 1, 9, 2, 4];
        assert_eq!(step(&mut data, 74, T + 1, &current), Some(SEND));
        assert_eq!(&data[..5], &[0, 2, 3, 1, 4]);
        assert_eq!(dispatch(76, &mut data, 2, 7), Some(0));
        assert_eq!(step(&mut data, 74, T + 2, &current), Some(STORED));
        assert_eq!(dispatch(76, &mut data, 2, 1), Some(0));
        assert_eq!(
            step(&mut data, 74, T + 3, &[1, 2, 5, 1, 9, 2, 6]),
            Some(SEND)
        );
        assert_eq!(data[4], 4);
        assert_eq!(step(&mut data, 73, T + 4, &[3, 4]), Some(STORED));
        assert_eq!(step(&mut data, 74, T + 5, &[1, 3, 5, 1, 10]), Some(SEND));
        assert_eq!(data[7], 1);
        assert_eq!(step(&mut data, 73, T + 6, &[2, 4]), Some(LATE));
        assert_eq!(step(&mut data, 73, T + 7, &[3, 0, 6]), Some(REJECT));
        assert_eq!(step(&mut data, 74, T + 8, &[1, 3, 5, 1, 10]), Some(CLEAR));
    }

    #[test]
    fn step_change_keeps_its_original_deadline_across_repeated_packets() {
        let mut data = [0; 96];
        assert_eq!(step(&mut data, 74, T, &[1, 0, 3, 1, 1]), Some(STORED));
        assert_eq!(step(&mut data, 73, T, &[0, 1, 0, 1]), Some(APPLY));
        let new = [1, 0, 3, 1, 2];
        assert_eq!(step(&mut data, 74, T + 1001, &new), Some(STORED));
        assert_eq!(dispatch(75, &mut data, 0, 0), Some(2));
        assert_eq!(step(&mut data, 74, T + 2000, &new), Some(STORED));
        assert_eq!(step(&mut data, 74, T + 2001, &new), Some(CLEAR));
        assert_eq!(dispatch(75, &mut data, 0, 0), Some(0));
        assert_eq!(dispatch(77, &mut data, 0, 0), Some(1));
        assert_eq!(dispatch(77, &mut data, 0, 0), Some(0));
    }

    #[test]
    fn capacity_and_stale_apply_are_bounded() {
        let mut data = [0; 96];
        for k in 0..8 {
            assert_eq!(step(&mut data, 73, T, &[k, 2]), Some(STORED));
        }
        assert_eq!(step(&mut data, 73, T, &[8, 2]), Some(REJECT));
        assert_eq!(data[8], 13);
        assert_eq!(step(&mut data, 74, T, &[1, 4, 5, 1]), Some(SEND));
        assert_eq!(data[7], 1);
        assert_eq!(step(&mut data, 73, T, &[4, 2, 0, 1]), Some(APPLY));
        assert_eq!(dispatch(76, &mut data, 1, 0), Some(1));
        assert_eq!(dispatch(76, &mut data, 1, 0), Some(0));
        for len in 0..96 {
            assert_eq!(dispatch(73, &mut data[..len], 0, 0), None);
        }
        assert_eq!(dispatch(78, &mut [5, 5, 8], 0, 0), Some(8));
        assert_eq!(dispatch(78, &mut [5, 6, 8], 0, 0), Some(0));
    }
}

// The first 96 words are the route/receipt ABI. The next 40 words
// stage one request and one response, followed by eight raw sets. The
// monitor spans this entire exchange. No Java or native global slot map.
const HEADER: usize = 96;
const WORDS: usize = 32;
const BUFFER: usize = 40;
const TOTAL: usize = HEADER + BUFFER + WORDS * 8;

fn pack(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    if data.len() != TOTAL {
        return None;
    }
    let (state, rest) = data.split_first_chunk_mut::<HEADER>()?;
    let (out, sets) = rest.split_first_chunk_mut::<BUFFER>()?;
    let slots = sets.as_chunks_mut::<WORDS>().0;
    if op == 73 {
        let count = state[1];
        let fits = (1..=8).contains(&count) && out.get(..4)?.iter().all(|&n| n >= count);
        state[3] = i32::from(state[3] == 1 && fits);
    }
    let action = dispatch(op, state, now, aux)?;
    let tag = state[4] << 24;
    out[36] = 0;
    match (op, action) {
        (73, STORED | APPLY) => {
            let slot = slots.get_mut(state[0] as usize)?;
            *slot = *out.get(4..)?.first_chunk::<WORDS>()?;
            if action == APPLY {
                for (i, cells) in slot.as_chunks::<4>().0.iter().enumerate() {
                    for (k, &v) in cells.iter().enumerate() {
                        *out.get_mut(k.wrapping_mul(8).wrapping_add(i))? = v;
                    }
                }
                out[0] |= tag;
            }
        }
        (74, SEND) => {
            *out.first_chunk_mut::<4>()? = [SEND, state[95], state[2], state[1]];
            *out.get_mut(4..)?.first_chunk_mut::<WORDS>()? = *slots.get(state[0] as usize)?;
            out[4] |= tag;
            out[36] = 36;
        }
        (74, CLEAR | END) => {
            *out.first_chunk_mut::<5>()? = [action, state[95], 0, state[1], state[94] & 4];
            out[36] = 5;
        }
        (75, 1) if (1..=8).contains(&state[2]) => {
            out[0] = state[2];
            out[1] = state[1];
            *out.get_mut(2..)?.first_chunk_mut::<WORDS>()? = *slots.get(state[0] as usize)?;
            out[36] = 2i32.checked_add(state[2] << 2)?;
        }
        (75, 2) => {
            out[0] = -1;
            out[1] = state[1];
            out[36] = 2;
        }
        (77, _) => {
            sets.fill(0);
            out.fill(0);
        }
        _ => {}
    }
    Some(action)
}

#[inline(never)]
pub(crate) fn exchange(
    op: i32,
    array: &d_kitkat_rt::jni::IntArray<'_>,
    now: i64,
    aux: i64,
) -> Option<i32> {
    // SETTLE and APPLY_CHECK cannot consume or publish a payload. Keep
    // the 8 raw 32-word slots and the 40-word output in the VM.
    if matches!(op, 118 | 195) {
        if array.length() != TOTAL as i32 {
            return None;
        }
        let mut words = [core::mem::MaybeUninit::uninit(); HEADER];
        let state = array.read(0, &mut words).ok()?;
        let result = dispatch(op, state, now, aux)?;
        array.write(0, state).ok()?;
        return Some(result);
    }
    let mut scratch = [core::mem::MaybeUninit::uninit(); TOTAL];
    let data = array.read_all(&mut scratch).ok()?;
    let result = pack(op, data, now, aux)?;
    array.write(0, data).ok()?;
    Some(result)
}

#[cfg(test)]
mod packed_tests {
    use super::*;
    #[test]
    fn immediate_columns_and_late_frame_share_one_raw_slot_without_staining_it() {
        for n in 1..=8 {
            for short in 0..5 {
                let mut w = [0; TOTAL];
                w[..5].copy_from_slice(&[1, 0, 3, 1, 1]);
                assert_eq!(pack(74, &mut w, 1000, 0), Some(STORED));
                w[..7].copy_from_slice(&[0, n, 0, 1, 0, 0, 7]);
                w[96..100].fill(n);
                if short < 4 {
                    w[96 + short] = n - 1;
                }
                let raw = core::array::from_fn::<_, WORDS, _>(|i| i as i32);
                w[100..132].copy_from_slice(&raw);
                let r = pack(73, &mut w, 1001, 0);
                if short < 4 {
                    assert_eq!(r, Some(STORED));
                    w[..7].copy_from_slice(&[1, 0, 3, 1, 1, 0, 7]);
                    assert_eq!(pack(74, &mut w, 1002, 0), Some(SEND));
                    assert_eq!(w[100], 7 << 24);
                    assert_eq!(w[132], 36);
                    let ticket = i64::from(w[95]);
                    assert_eq!(pack(118, &mut w, ticket, 3), Some(1));
                } else {
                    assert_eq!(r, Some(APPLY));
                    assert_eq!(w[96], 7 << 24);
                    assert_eq!(w[104], 1);
                    assert_eq!(w[112], 2);
                    assert_eq!(w[120], 3);
                }
                assert_eq!(pack(75, &mut w, 0, 0), Some(1));
                assert_eq!(w[132], 2 + 4 * n);
                assert_eq!(&w[98..130], &raw);
                assert_eq!(pack(77, &mut w, 0, 0), Some(1));
                assert!(w[96..].iter().all(|&x| x == 0));
            }
        }
        assert_eq!(pack(74, &mut [0; TOTAL - 1], 0, 0), None);
    }
}
