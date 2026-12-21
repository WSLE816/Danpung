// SPDX-License-Identifier: GPL-3.0-or-later
//! Last projection attempt in this ACC cycle. No polling and no device identifiers.
//! The numbers 11/12 refer only to the GPM/DiPO observers, never to owners of a grant.

use super::{Event, Slot};

pub(super) const AA: u32 = 11;
pub(super) const CP: u32 = 12;
const BT: u32 = 1;
const SAME: u32 = 2;
const AUTO_OFF: u32 = 3;
const CALL: u32 = 4;
const CAMERA: u32 = 5;
const POWER: u32 = 6;
const VOICE: u32 = 7;
const REQUEST: u32 = 9;
const FRONT: u32 = 10;
const STOP: u32 = 11;
const WAIT: u32 = 13;
const LINK_WINDOW: u32 = 90_000;

#[derive(Default, Debug)]
pub(super) struct Trace {
    source: u32,
    wired: u8, // 0 unknown, 1 wireless, 2 cable
    same: bool,
    ended: bool,
    reason: u32,
    ap: u32, // availability at session start, not proof of a Wi-Fi client
    first: u32,
    bluetooth: bool,
    session: Option<u32>,
    screen: Option<u32>,
    request: Option<u32>,
    front: Option<u32>,
}

fn offset(first: u32, observed: u32) -> u32 {
    (observed.wrapping_sub(first) as i32).max(0) as u32
}

fn stamp(value: Option<u32>) -> String {
    value.map_or_else(|| "x".into(), |n| n.to_string())
}

fn transport(flags: u32) -> u8 {
    match flags & 48 {
        16 => 1,
        32 => 2,
        _ => 0,
    }
}

fn aa_guard(bits: u32) -> u32 {
    if bits & 256 != 0 {
        FRONT
    } else if bits & 512 == 0 {
        AUTO_OFF
    } else if bits & 8 != 0 {
        CAMERA
    } else if bits & 16 != 0 {
        CALL
    } else if bits & 6 != 0 {
        POWER
    } else if bits & 32 != 0 {
        VOICE
    } else if bits & 65 != 65 {
        WAIT
    } else {
        0
    }
}

impl Trace {
    pub(super) fn observe(&mut self, e: Event, now: u32, begin: bool, slots: &[Slot]) {
        if matches!(e.source, 2 | 3) {
            if e.flags & 1 == 0 {
                if self.source == e.source && self.session.is_some() {
                    self.ended = true;
                }
                return;
            }
            if begin {
                let mode = transport(e.flags);
                // A successful SPP exchange is a protocol observation, not a phone ID.
                // Never associate it across cable, new ACC, long gaps or another protocol.
                let bt = mode == 1
                    && self.source == e.source
                    && self.session.is_none()
                    && self.bluetooth
                    && now.wrapping_sub(self.first) <= LINK_WINDOW;
                let first = if bt { self.first } else { now };
                let ap = if mode == 1 {
                    slots
                        .get(if e.source == 2 { 4 } else { 7 })
                        .map_or(0, |s| s.flags)
                } else {
                    0
                };
                *self = Self {
                    source: e.source,
                    wired: mode,
                    first,
                    bluetooth: bt,
                    session: Some(offset(first, now)),
                    ap,
                    ..Self::default()
                };
            }
            if self.source == e.source && !self.ended && e.flags & 2 != 0 {
                self.screen.get_or_insert(offset(self.first, now));
            }
            return;
        }
        if !matches!(e.source, AA | CP) {
            return;
        }
        let owner = e.source - 9;
        let (Some(active), Some(observer)) =
            (slots.get(owner as usize), slots.get(e.source as usize))
        else {
            return;
        };
        if e.flags == BT {
            if active.flags & 1 != 0
                || observer.start < active.start
                || self.session.is_some() && !self.ended
            {
                return;
            }
            if !self.bluetooth
                || self.session.is_some()
                || self.source != owner
                || now.wrapping_sub(self.first) > LINK_WINDOW
            {
                *self = Self {
                    source: owner,
                    first: now,
                    bluetooth: true,
                    ..Self::default()
                };
            }
            return;
        }
        if self.source != owner
            || self.session.is_none()
            || self.ended
            || active.flags & 1 == 0
            || active.generation != e.generation
            || (active.pid, active.start) != (observer.pid, observer.start)
        {
            return;
        }
        let delay = offset(self.first, now);
        let status = if e.flags >= 128 {
            aa_guard(e.flags)
        } else {
            e.flags
        };
        match status {
            SAME => self.same = self.wired == 1,
            REQUEST => {
                self.request.get_or_insert(delay);
                self.reason = 0;
            }
            FRONT => {
                self.front.get_or_insert(delay);
                self.reason = 0;
            }
            STOP => self.reason = STOP,
            _ if self.front.is_none() && self.reason != STOP => self.reason = status,
            _ => (),
        }
    }

    pub(super) fn foreground(&self, role: u32) -> Option<u32> {
        if self.ended || role != self.source && role != self.source + 9 { return None; }
        self.front?.checked_sub(self.session?)
    }

    pub(super) fn report(&self) -> String {
        if self.source == 0 {
            return "timeline none".into();
        }
        format!(
            "timeline {},{},{},{},{},{},{},{},{},{},{}",
            self.source,
            self.wired,
            u8::from(self.same),
            u8::from(self.ended),
            self.reason,
            self.ap,
            u8::from(self.bluetooth),
            stamp(self.session),
            stamp(self.screen),
            stamp(self.request),
            stamp(self.front)
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::hub::Coordinator;

    fn accept(h: &mut Coordinator, source: u32, flags: u32, generation: u64, ms: u32) {
        let seq = h
            .roles
            .get(source as usize)
            .map_or(1, |s| s.seq.wrapping_add(1));
        let e = Event {
            epoch: h.grant.epoch,
            source,
            flags,
            generation,
            seq,
            ms,
        };
        assert!(h.apply(e, 8, 1, ms));
    }

    #[test]
    fn flags_never_confirm_foreground_or_trigger_a_new_grant() {
        let mut h = Coordinator::new(9, false);
        accept(&mut h, 4, 3, 4, 5);
        accept(&mut h, AA, BT, 0, 10);
        assert_eq!(h.trace.report(), "timeline 2,0,0,0,0,0,1,x,x,x,x");
        accept(&mut h, 2, 17, 4, 20);
        let before = h.grant;
        accept(&mut h, AA, SAME, 4, 21);
        accept(&mut h, AA, 128 | 512 | 8, 4, 22);
        assert_eq!(h.trace.reason, CAMERA);
        accept(&mut h, AA, 128 | 512 | 16, 4, 25);
        assert_eq!(h.trace.reason, CALL);
        accept(&mut h, 2, 17 | 2 | 64, 4, 30);
        assert_eq!(h.trace.report(), "timeline 2,1,1,0,4,3,1,10,20,x,x");
        accept(&mut h, AA, REQUEST, 4, 55);
        accept(&mut h, AA, FRONT, 3, 58);
        assert!(h.trace.front.is_none());
        accept(&mut h, AA, FRONT, 4, 80);
        accept(&mut h, AA, FRONT, 4, 110);
        assert_eq!(h.trace.report(), "timeline 2,1,1,0,0,3,1,10,20,45,70");
        assert_eq!(h.grant, before);
        accept(&mut h, 2, 0, 5, 123);
        assert!(h.trace.ended);
        h.power(true);
        assert_eq!(h.trace.report(), "timeline none");
    }

    #[test]
    fn fresh_protocol_or_cable_discards_wireless_steps_and_keeps_stop_neutral() {
        let mut h = Coordinator::new(7, false);
        accept(&mut h, CP, BT, 0, 100);
        accept(&mut h, 3, 33, 6, 120);
        accept(&mut h, CP, SAME, 6, 121);
        accept(&mut h, CP, STOP, 6, 134);
        accept(&mut h, 3, 0, 7, 150);
        assert_eq!(h.trace.report(), "timeline 3,2,0,1,11,0,0,0,x,x,x");
        accept(&mut h, AA, BT, 0, 200);
        accept(&mut h, 3, 17, 8, 210);
        accept(&mut h, CP, SAME, 8, 211);
        assert_eq!(h.trace.report(), "timeline 3,1,1,0,0,0,0,0,x,x,x");
        accept(&mut h, 3, 0, 9, 360);
        accept(&mut h, AA, BT, 0, 400);
        accept(&mut h, 2, 17, 10, LINK_WINDOW + 401);
        assert!(!h.trace.bluetooth);
        assert_eq!(aa_guard(128 | 512 | 2), POWER);
        assert_eq!(aa_guard(128 | 512 | 32), VOICE);
        assert_eq!(aa_guard(128 | 512 | 65), 0);
        assert_eq!(aa_guard(128 | 256), FRONT);
        assert_eq!(aa_guard(128), AUTO_OFF);
    }
}
