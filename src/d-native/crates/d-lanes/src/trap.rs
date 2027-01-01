// SPDX-License-Identifier: GPL-3.0-or-later
//! Companion to warning.rs. The phone process owns renewal, Navi decides
//! which single field of the last 22-word stock record can be replaced.
//! All state travels with its Java monitor. No static cross-trip storage.
use super::standard::ar_type;
use d_kitkat_rt::{record, words::Record};

const OUTPUT: i32 = 27;
const STEP: i32 = 28;
const DUE: i32 = 29;
const CHECK: i32 = 30;
const LEASE: i32 = 31;
const EXPIRE: i32 = 32;
const STOCK: i32 = 33;
const CORRECT: i32 = 34;
const LIVE: i32 = 35;
const DELAY: i32 = 36;
const MIRROR: i32 = 37;
const READ: i32 = 38;
const PAIR: i32 = 39;

const RENEW_MS: i64 = 1000;
const SETTLE_MS: i64 = 250;
const LEASE_MS: i64 = 3500;
const WARN_MS: i64 = 2500;
const EV_ON: i32 = 1;
const EV_BAR: i32 = 2;
const EV_YIELD: i32 = 3;
const EV_STOCK: i32 = 4;
const EV_END: i32 = 5;
const EV_EXPIRE: i32 = 6;
const EV_SEND: i32 = 10;
const EV_SEND_END: i32 = 11;
const EV_NOPROJ: i32 = 13;
const EV_SEND_MAIN: i32 = 15;
const EV_SEND_STEP: i32 = 16;

record!(Sender {
    path: i32,
    wanted: i32,
    sent: i32,
    fresh: bool,
    output_at: i64,
    sent_at: i64,
    settled: bool,
    identity: [i32; 5]
});

impl Sender {
    fn changed(&self) -> bool {
        self.fresh || self.wanted != self.sent
    }
    fn due(&self, now: i64) -> i32 {
        if self.changed() {
            return 0;
        }
        if self.sent <= 0 {
            return -1;
        }
        let age = now.saturating_sub(self.sent_at);
        if (0..RENEW_MS).contains(&age) {
            (RENEW_MS.saturating_sub(age)) as i32
        } else {
            0
        }
    }
    fn output(&mut self, path: i32, kind: i32, bar: i32, facts: i32, now: i64) -> i32 {
        let bind = ar_type(kind) && (1..=100).contains(&bar) && facts & 1 != 0;
        let start = bind && facts & 4 == 0;
        let wanted = if bind { bar } else { 0 };
        self.fresh = bind && facts & 2 == 0;
        let wake = start || self.fresh || self.wanted != wanted;
        self.path = path;
        self.wanted = wanted;
        self.output_at = now;
        self.settled = false;
        i32::from(wake) | (i32::from(start) << 1) | (i32::from(bind) << 2)
    }
    fn step(&mut self, why: i32, key: Option<&[i32; 5]>, now: i64) -> Option<i32> {
        if self.due(now) != 0 {
            return None;
        }
        self.sent_at = now;
        if self.changed() {
            self.fresh = false;
            self.sent = self.wanted;
            self.settled = false;
            return Some(if self.sent > 0 { EV_SEND } else { EV_SEND_END });
        }
        // A fresh output can race the identity check. Keep its first
        // quarter-second alive until the corresponding maneuver has settled.
        if (0..SETTLE_MS).contains(&now.saturating_sub(self.output_at)) {
            return Some(0);
        }
        let end = if why != 0 {
            why
        } else if let Some(key) = key {
            if !self.settled {
                self.identity = *key;
                self.settled = true;
                0
            } else if self
                .identity
                .iter()
                .zip(key)
                .fold(0, |v, (a, b)| v | (a ^ b))
                == 0
            {
                0
            } else {
                EV_SEND_STEP
            }
        } else {
            EV_SEND_MAIN
        };
        if end != 0 {
            self.sent = 0;
            self.wanted = 0;
            self.settled = false;
        }
        Some(end)
    }
}

fn send(op: i32, v: &mut [i32], now: i64) -> Option<i32> {
    let (args, mem) = v.split_first_chunk_mut::<9>()?;
    let mut s = Sender::get(&mut mem.iter())?;
    let result = match op {
        OUTPUT => {
            let result = s.output(args[0], args[1], args[2], args[3], now);
            let sequence = mem.get_mut(14)?;
            *sequence = if (1..99_999_999).contains(sequence) { sequence.wrapping_add(1) } else { 1 };
            result
        }
        STEP => {
            let key = if args[2] != 0 {
                Some(args.get(4..)?.try_into().ok()?)
            } else {
                None
            };
            if let Some(ev) = s.step(args[1], key, now) {
                args[0] = s.path;
                args[1] = s.sent;
                args[2] = ev;
                1
            } else {
                0
            }
        }
        DUE => return Some(s.due(now).saturating_add(1)),
        _ => return None,
    };
    s.put(&mut mem.iter_mut())?;
    Some(result)
}

const SAME: i32 = 1;
const CURRENT: i32 = 2;
const PROJECTING: i32 = 4;
const BUSY: i32 = 8;
const BIND: i32 = 1;
const RESTORE: i32 = 2;
const HELD: i32 = 4;
const ZONE: i32 = 8;
const CLOSE: i32 = 16;
const SKIP: i32 = 32;

record!(Lease {
    path: i32,
    bar: i32,
    stamp: i64,
    until: i64,
    applied_bar: i32,
    yielded: bool
});
struct Action {
    event: i32,
    bar: i32,
    flags: i32,
}
impl Action {
    fn new(event: i32, bar: i32, flags: i32) -> Self {
        Self { event, bar, flags }
    }
    fn idle() -> Self {
        Self::new(0, -1, 0)
    }
}
struct Request {
    path: i32,
    bar: i32,
    flags: i32,
    camera: i32,
    now: i64,
    stamp: i64,
}
impl Request {
    fn on(&self, mask: i32) -> bool {
        self.flags & mask == mask
    }
}
impl Lease {
    fn open(&self, now: i64) -> bool {
        self.until != 0 && now >= self.stamp && now < self.until
    }
    fn accepts(&self, i: &Request) -> bool {
        if !matches!(i.path, 1 | 2)
            || i.stamp < 0
            || !(0..LEASE_MS).contains(&i.now.saturating_sub(i.stamp))
            || i.on(SAME) && (i.stamp < self.stamp || self.until == 0 && i.stamp == self.stamp)
        {
            return false;
        }
        if i.bar == 0 {
            i.path == self.path && i.on(SAME)
        } else {
            (1..=100).contains(&i.bar) && i.on(CURRENT)
        }
    }
    fn end(&mut self, ev: i32) -> Action {
        if self.until == 0 {
            return Action::idle();
        }
        self.until = 0;
        self.yielded = false;
        let restore = self.applied_bar > 0;
        self.applied_bar = 0;
        Action::new(ev, -1, CLOSE | if restore { RESTORE } else { 0 })
    }
    fn grant(&mut self, i: &Request) -> Action {
        if i.bar == 0 {
            self.stamp = i.stamp;
            return self.end(EV_END);
        }
        if !i.on(PROJECTING) {
            return if self.until != 0 {
                self.end(EV_NOPROJ)
            } else {
                Action::new(EV_NOPROJ, -1, 0)
            };
        }
        let active = self.until != 0 && i.now < self.until;
        self.stamp = i.stamp;
        self.until = i.stamp.saturating_add(LEASE_MS);
        self.path = i.path;
        self.bar = i.bar;
        let mut a = self.display(i, LEASE, active);
        a.flags |= BIND;
        a
    }
    fn display(&mut self, i: &Request, op: i32, active: bool) -> Action {
        let previous = self.applied_bar;
        self.applied_bar = 0;
        if i.camera > 0 {
            return if op == LEASE {
                Action::idle()
            } else {
                Action::new(0, i.camera, 0)
            };
        }
        if op != LEASE && !active {
            if op == STOCK {
                if !i.on(PROJECTING) {
                    self.until = 0
                }
                return Action::new(0, -1, CLOSE | SKIP);
            }
            return Action::idle();
        }
        if i.on(BUSY) {
            if op == CORRECT {
                return Action::idle();
            }
            let ev = if self.yielded { 0 } else { EV_YIELD };
            self.yielded = true;
            let restore = op == LEASE && previous > 0;
            return Action::new(ev, -1, HELD | CLOSE | if restore { RESTORE } else { 0 });
        }
        self.applied_bar = self.bar;
        if op == CORRECT {
            return Action::new(0, self.bar, 0);
        }
        self.yielded = false;
        if op == STOCK {
            return Action::new(EV_STOCK, self.bar, ZONE);
        }
        if active && previous == self.bar {
            return Action::idle();
        }
        Action::new(if active { EV_BAR } else { EV_ON }, self.bar, ZONE)
    }
}

fn navi(op: i32, v: &mut [i32], now: i64, stamp: i64) -> Option<i32> {
    let (args, mem) = v.split_first_chunk_mut::<10>()?;
    let mut s = Lease::get(&mut mem.iter())?;
    // A Binder failure between transactions clears just the applied flag.
    if args[8] == 0 {
        s.applied_bar = 0
    }
    let i = Request {
        path: args[0],
        bar: args[1],
        flags: args[2],
        camera: args[3],
        now,
        stamp,
    };
    let a = match op {
        CHECK => return Some(i32::from(s.accepts(&i))),
        LEASE if s.accepts(&i) => s.grant(&i),
        EXPIRE if !s.open(now) => s.end(EV_EXPIRE),
        EXPIRE => Action::idle(),
        STOCK | CORRECT => {
            let active = i.on(PROJECTING | CURRENT) && s.open(now);
            s.display(&i, op, active)
        }
        LIVE => return Some(i32::from(s.open(now))),
        DELAY => return Some(s.until.saturating_sub(now).clamp(0, LEASE_MS) as i32),
        _ => return None,
    };
    args[4] = a.event;
    args[5] = a.bar;
    args[6] = s.path;
    args[7] = s.bar;
    args[8] = i32::from(s.applied_bar > 0);
    args[9] = a.flags;
    s.put(&mut mem.iter_mut())?;
    Some(1)
}

record!(Mirror {
    path: i32,
    bar: i32,
    cycle: i32,
    at: i64
});
fn mirror(op: i32, v: &mut [i32], now: i64, at: i64) -> Option<i32> {
    let (args, mem) = v.split_at_mut_checked(5)?;
    let mut m = Mirror::get(&mut mem.iter())?;
    let [path, bar, cycle, generation, current] = *args else {
        return None;
    };
    let result = match op {
        MIRROR => {
            if !matches!(path, 1 | 2)
                || cycle < 0
                || cycle != generation
                || !(0..=100).contains(&bar)
                || bar % 10 != 0
                || bar > 0 && current == 0
                || at <= 0
                || at < m.at
                || !(0..WARN_MS).contains(&now.saturating_sub(at))
            {
                return Some(0);
            }
            m = Mirror {
                path,
                bar,
                cycle,
                at,
            };
            1
        }
        READ if path == 0 => {
            m.bar = 0;
            m.at = now;
            0
        }
        READ if m.path != path => return Some(0),
        READ => {
            if current == 0
                || m.cycle != generation
                || !(0..WARN_MS).contains(&now.saturating_sub(m.at))
            {
                m.bar = 0
            }
            m.bar
        }
        _ => return None,
    };
    m.put(&mut mem.iter_mut())?;
    Some(result)
}

// Form the exact OEM traffic record at the same boundary as the lease
// decision. An empty action carries no record. Never touch the stock copy.
const WARN_DISTANCE: i32 = 8;
const WARN_RELEASE: i32 = 9;
const BAR_INDEX: usize = 11;
const SAMPLE: i32 = 1;

fn materialize(row: &mut [i32], event: i64, bar: i64) -> Option<i32> {
    let (sample, fields) = row.split_first_mut()?;
    let record: &mut [i32;22] = fields.try_into().ok()?;
    let flags = *sample;
    *sample = i32::try_from(event).ok()?;
    if bar < 0 && flags & RESTORE == 0 { return Some(1); }
    if flags & SAMPLE == 0 {
        record.fill(0);
        record[2] = 3; // no speed alarm, even before the first OEM record
    }
    if bar >= 0 { record[BAR_INDEX] = i32::try_from(bar).ok()?; }
    Some(23)
}

// 1 sends, 2 probes the live owner, 4 rebuilds from the latest OEM record,
// 8 identifies a camera release/refresh. Newer stock always wins a release.
fn output_plan(row: &[i32], changed: i64) -> Option<i32> {
    let [event, rest @ ..] = row else { return None };
    if rest.len() != 22 || !matches!(changed,0|1) { return None; }
    Some(match *event {
        WARN_RELEASE if changed != 0 => 0,
        WARN_RELEASE | WARN_DISTANCE => 1 | 4 | 8,
        EV_ON | EV_BAR => 1 | 2 | ((changed as i32) << 2),
        _ => 1 | ((changed as i32) << 2),
    })
}

// The VM rechecks the exact packet identity across the cluster getter
// and the Binder call. A stale failure can't revoke the new bar's restore.
// At most three follow-up sends may reconcile a newer stock observation.
fn receipt(row: &[i32], facts: i64, stage: i64) -> Option<i32> {
    const CHANGED: i64 = 1;
    const REPLACED: i64 = 2;
    const SENT: i64 = 4;
    const RESET_BAR: i32 = 16;
    const RESET_WARNING: i32 = 32;
    if row.len() != 23 || facts & !7 != 0 || !(0..=5).contains(&stage) {
        return None;
    }
    if facts & REPLACED != 0 {
        return Some(0);
    }
    let changed = facts & CHANGED != 0;
    match stage {
        0 => output_plan(row,facts),
        1 if facts & SENT != 0 => Some(1),
        1 if !changed => {
            let extra = if matches!(row.first(),Some(&WARN_DISTANCE | &WARN_RELEASE)) {
                RESET_WARNING
            } else { 0 };
            Some(RESET_BAR | extra)
        }
        2..=4 if changed => Some(4),
        _ => Some(0),
    }
}

#[inline(never)]
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        206 => materialize(v,now,aux),
        207 => receipt(v,now,aux),
        OUTPUT..=DUE => send(op, v, now),
        CHECK..=DELAY => navi(op, v, now, aux),
        MIRROR | READ => mirror(op, v, now, aux),
        // The current turn has no gauge. Never lend the camera gauge to
        // an arrival shape or a non-AR symbol.
        PAIR => Some(i32::from(
            matches!(v,[shape,_,0,..] if *shape>=64&&!matches!(*shape,112..=114)&&aux>0),
        )),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn actuator_never_uses_an_expired_release_or_turn_on_a_stale_lease() {
        let mut stock=[37;23];
        for flags in 0..4 {
            for bar in [-1,0,1,95] {
                stock.fill(37);
                stock[0]=flags;
                let size=materialize(&mut stock,2,bar).unwrap();
                assert_eq!(size,if bar<0 && flags&2==0 {1} else {23});
                if size>1 {
                    for (i,&field) in stock[1..].iter().enumerate() {
                        let before=if flags&1!=0 {37} else if i==2 {3} else {0};
                        assert_eq!(field, if i==11 && bar>=0 {bar as i32} else {before});
                    }
                }
            }
        }
        assert_eq!(output_plan(&stock,0), Some(3));
        assert_eq!(output_plan(&stock,1), Some(7));
        stock[0]=WARN_DISTANCE;
        assert_eq!(output_plan(&stock,1), Some(13));
        stock[0]=WARN_RELEASE;
        assert_eq!(output_plan(&stock,0), Some(13));
        assert_eq!(output_plan(&stock,1), Some(0));
        assert!(output_plan(&stock[1..],0).is_none());
    }
    #[test]
    fn an_obsolete_failure_never_resets_a_newer_strip() {
        for event in [EV_ON,EV_BAR,WARN_RELEASE,WARN_DISTANCE] {
            let mut row=[0;23];
            row[0]=event;
            for stage in 0..=5 {
                for outcome in 0..=7 {
                    if outcome & 2 != 0 { assert_eq!(receipt(&row,outcome,stage),Some(0)); }
                }
            }
            let failed=if matches!(event,WARN_RELEASE|WARN_DISTANCE) {48} else {16};
            assert_eq!(receipt(&row,0,1),Some(failed));
            assert_eq!(receipt(&row,1,1),Some(0));
            assert_eq!(receipt(&row,4,1),Some(1));
            for round in 0..=3 {
                assert_eq!(receipt(&row,1,2+round),Some(if round<3 {4} else {0}));
                assert_eq!(receipt(&row,0,2+round),Some(0));
            }
        }
    }
    #[test]
    fn renewal_checks_a_settled_identity_only() {
        let mut s = Sender::default();
        assert_eq!(s.output(1, 17, 60, 1, 4000), 7);
        assert_eq!(s.step(0, None, 4000), Some(EV_SEND));
        assert_eq!(s.due(4999), 1);
        assert_eq!(s.output(1, 17, 60, 7, 4751), 4);
        assert_eq!(s.step(EV_SEND_MAIN, None, 5000), Some(0));
        let k = [1, 2, 3, 4, 5];
        assert_eq!(s.step(0, Some(&k), 6000), Some(0));
        assert_eq!(s.step(0, Some(&k), 7000), Some(0));
        assert_eq!(s.step(0, Some(&[1, 2, 3, 4, 6]), 8000), Some(EV_SEND_STEP));
        assert_eq!(s.due(9000), -1);
    }
    #[test]
    fn lease_expiry_owner_and_stock_priority() {
        let mut v = [0; 20];
        v[..3].copy_from_slice(&[1, 50, CURRENT | PROJECTING]);
        assert_eq!(dispatch(CHECK, &mut v, 4500, 1000), Some(0));
        assert_eq!(dispatch(LEASE, &mut v, 4499, 1000), Some(1));
        assert_eq!(&v[4..6], &[EV_ON, 50]);
        v[2] |= SAME | BUSY;
        assert_eq!(dispatch(LEASE, &mut v, 4499, 2000), Some(1));
        assert_eq!(v[4], EV_YIELD);
        assert_ne!(v[9] & RESTORE, 0);
        assert_eq!(dispatch(CHECK, &mut v, 4499, 1999), Some(0));
        assert_eq!(dispatch(EXPIRE, &mut v, 5500, 0), Some(1));
        assert_eq!(v[4], EV_EXPIRE);
        assert_eq!(dispatch(CHECK, &mut v, 5100, 2000), Some(0));
        v[1] = 0;
        v[2] = 0;
        assert_eq!(dispatch(CHECK, &mut v, 5100, 5099), Some(0));
    }
    #[test]
    fn a_late_or_wrong_phone_broadcast_cannot_revive_the_mirror() {
        let mut v = [1, 70, 2, 2, 1, 0, 0, 0, 0, 0];
        assert_eq!(dispatch(MIRROR, &mut v, 1000, 980), Some(1));
        v[0] = 2;
        assert_eq!(dispatch(READ, &mut v, 1020, 0), Some(0));
        v[0] = 1;
        assert_eq!(dispatch(READ, &mut v, 3479, 0), Some(70));
        assert_eq!(dispatch(READ, &mut v, 3480, 0), Some(0));
        assert_eq!(dispatch(MIRROR, &mut v, 3480, 979), Some(0));
        assert_eq!(dispatch(PAIR, &mut [112, 45, 0], 0, 600), Some(0));
    }
}
