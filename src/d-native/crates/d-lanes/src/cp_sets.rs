// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay 0x5204 sets are bound to 0x5201 route indices. A set arriving
//! without an index belongs to the *next* route packet, even if only the
//! distance changes. The Android hook keeps the raw rows and Binder owner.
use d_kitkat_rt::{record, words::Record};

const STORED: i32 = 0;
const APPLY: i32 = 1;
const SEND: i32 = 2;
const CLEAR: i32 = 3;
const END: i32 = 4;
const REJECT: i32 = 6;
const LATE: i32 = 8;
const RETRY_BLANK: i32 = 9;
const INVALIDATE: i32 = 1;
const NEW_EPOCH: i32 = 2;
const WITHDRAW_HINT: i32 = 4;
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

    fn visible(&self) -> Option<usize> {
        if self.seen && self.state != 0 && self.shown == 1 && self.current >= 0 {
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
        if self.seen && moved || back || restarted || state == 0 {
            io[9] |= INVALIDATE;
        }
        self.seen = true;
        self.dirty = false;
        self.state = state;
        self.current = current;
        self.total = total;
        self.shown = shown;
        if state == 0 {
            io[9] |= NEW_EPOCH | WITHDRAW_HINT;
            self.slots = [Slot::default(); 8];
            self.applied = 0;
            let had = self.displayed != 0 || pending || occupied;
            self.displayed = 0;
            return Some(if had { END } else { STORED });
        }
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

pub(crate) fn dispatch(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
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
    let mut r = Route::get(&mut state.iter())?;
    if !r.ready {
        r = Route::fresh(0);
    }
    let action = match op {
        73 => r.store(io, now)?,
        74 => r.route(io, now)?,
        75 => return r.shown(io),
        76 => r.acknowledge(now as i32, aux as i32),
        77 => {
            let had = r.seen || r.displayed != 0 || r.slots.iter().any(|s| s.tag != 0);
            r = Route::fresh(r.generation);
            i32::from(had)
        }
        _ => return None,
    };
    io[6] = r.current;
    io[7] = r.slots.iter().filter(|s| s.tag != 0).count() as i32;
    r.put(&mut state.iter_mut())?;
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
