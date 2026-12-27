// SPDX-License-Identifier: GPL-3.0-or-later
//! GPM's half of the lane handoff. Only confirmed main receipts are eligible.
//! The receiver owns the frame. Navi keeps the independent OEM clock.
use crate::guidance::{family, matched};
use d_common::lane_signal::{self, ARRIVAL, LEFT, RIGHT, STRAIGHT, U_TURN};
use d_kitkat_rt::{record, words::Record};
const HOLD_MS: i64 = 600_000;
const PAIR_MS: i64 = 1500;
const SCALE: i64 = 3600;

record!(Report {
    now: i64,
    measured: i64,
    epoch: i64,
    step: i64,
    state_at: i64,
    speed: i32,
    stood: bool,
    kind: i32,
    event: i32,
    side: i32,
    meters: i32,
    alert: bool,
    steps: i32,
    raw: bool,
    second_kind: i32
});
record!(History {
    epoch: i64,
    step: i64,
    state: i64,
    at: i64,
    kind: i32,
    family: i32,
    meters: i32,
    order: bool,
    driven: bool,
    way: i64,
    seen: i64,
    speed: i32,
    state_at: i64,
    ahead: i64,
    from: i32,
    signal: i32
});

fn continues(kind: i32) -> bool {
    matches!(kind, 2 | 27..=29)
}

impl Report {
    fn direction(self) -> i32 {
        // A roundabout exit angle does not describe its approach.
        if continues(self.kind) || matches!(self.kind, 32..=36 | 43 | 45) {
            STRAIGHT
        } else if !(3..=9).contains(&self.event) || !matches!(self.side, 1 | 2) {
            0
        } else if self.event == 6 {
            U_TURN
        } else if self.side == 2 {
            RIGHT
        } else {
            LEFT
        }
    }
}

impl History {
    fn drive(&mut self, r: Report) {
        // During silence, use the faster reading. Bound the interval when
        // either endpoint is unknown or the vehicle has stopped in between.
        let elapsed = r.now.saturating_sub(self.seen);
        let time = if self.speed <= 0 || r.speed <= 0 || r.stood {
            elapsed.min(3000)
        } else {
            elapsed
        };
        let speed = self.speed.max(r.speed).max(0);
        self.way = self
            .way
            .saturating_add(time.saturating_mul(i64::from(speed)));
        self.seen = r.now;
        self.speed = r.speed;
    }
    fn sample(&mut self, r: Report) {
        let mut direction = r.direction();
        let speed = i64::from(r.speed.max(0));
        let nearer = i64::from(self.meters).saturating_sub(i64::from(r.meters));
        let (carry, drift, ambiguous) = if self.meters < 1000 {
            (40, 20, 200)
        } else {
            (140, 120, 300)
        };
        let same = self.epoch == r.epoch;
        // An unpaired increase predicts only the next STATE of this route.
        // The first sample after a reroute must retire the old prediction.
        if !same {
            self.ahead = 0;
            self.from = 0;
        }
        let silent = same && self.state_at == r.state_at;
        let ahead =
            self.ahead > 0 && (0..=PAIR_MS).contains(&r.measured.saturating_sub(self.ahead));
        let on = same
            && nearer >= -5
            && (silent || !ahead)
            && nearer.saturating_sub(carry).saturating_mul(1000)
                <= r.measured.saturating_sub(self.at).saturating_mul(48);
        let over = same
            && self.driven
            && nearer < -5
            && i64::from(self.meters)
                .saturating_mul(SCALE)
                .saturating_sub(self.way)
                <= (15 * SCALE).saturating_add(speed.saturating_mul(1000));

        // The phone can send the next distance before its direction. Do not
        // reuse an already reached turn while waiting for the following STATE.
        let uncertain =
            silent && !continues(r.kind) && (if self.family == 0 { ahead } else { over });
        if uncertain {
            direction = 0;
        }
        if silent && nearer < -5 {
            self.ahead = r.measured;
            self.from = if self.family > STRAIGHT {
                self.meters
            } else if ahead {
                self.from
            } else {
                0
            };
        }
        let mut order = !continues(r.kind)
            && (direction == STRAIGHT || direction != 0 && (5..=12).contains(&r.kind));
        let feasible = nearer.saturating_sub(drift).saturating_mul(SCALE) <= self.way;
        let mut signal = if uncertain {
            0
        } else {
            lane_signal::encode(direction, r.event, r.kind)
        };
        if same && continues(r.kind) {
            if on
                && (if self.family == 0 {
                    continues(self.kind)
                } else {
                    feasible
                })
            {
                direction = self.family;
                signal = self.signal;
                order = self.order;
            } else if (self.family > STRAIGHT || self.family == 0 && self.state == r.step)
                && (-50..=ambiguous).contains(&nearer)
                || !silent && ahead && self.from > 0 && r.meters.saturating_sub(self.from) <= 50
            {
                direction = 0;
                signal = 0;
            }
        }
        let known = same
            && direction == self.family
            && (signal == ARRIVAL) == (self.signal == ARRIVAL)
            && order == self.order
            && (on || self.state == r.step && nearer >= -50 && !over);
        self.driven = known && feasible && (self.driven || nearer > 0 && self.way > 0);
        if !known || nearer != 0 {
            self.at = r.measured;
            self.way = r.now.saturating_sub(r.measured).saturating_mul(speed);
        }
        if !known {
            self.step = self.step.saturating_add(1).max(r.step);
        }
        self.state_at = r.state_at;
        self.state = r.step;
        self.epoch = r.epoch;
        self.kind = r.kind;
        self.family = direction;
        self.signal = signal;
        self.order = order;
        self.meters = r.meters;
    }
    fn publish(&mut self, r: Report) -> bool {
        self.drive(r);
        // A camera says nothing about the instruction before it. Keep the
        // original receipt's clock, direction and distance.
        let at = if r.alert { self.at } else { r.measured };
        if r.epoch <= 0
            || r.steps <= 0
            || !matched(r.kind, r.event, r.side)
            || !(0..=HOLD_MS).contains(&r.now.saturating_sub(at))
            || !r.alert && (!r.raw || r.meters <= 0 || r.steps > 1 && family(r.second_kind) == 1)
        {
            return false;
        }
        if !r.alert {
            self.sample(r);
        }
        self.epoch == r.epoch
    }
}

pub(super) fn update(words: &mut [i32]) -> Option<i32> {
    let (message, storage) = words.split_at_mut_checked(20)?;
    let r = Report::get(&mut message.iter())?;
    let mut h = History::get(&mut storage.iter())?;
    let publish = h.publish(r);
    h.put(&mut storage.iter_mut())?;
    if publish {
        let mut out = message.iter_mut();
        h.step.put(&mut out)?;
        h.at.put(&mut out)?;
        h.signal.put(&mut out)?;
        h.order.put(&mut out)?;
        h.driven.put(&mut out)?;
        h.meters.put(&mut out)?;
    }
    Some(i32::from(publish))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn initial() -> Report {
        Report {
            now: 5000,
            measured: 5000,
            epoch: 1,
            step: 3,
            state_at: 4990,
            speed: 36,
            kind: 8,
            event: 4,
            side: 2,
            meters: 65,
            steps: 1,
            raw: true,
            ..Report::default()
        }
    }

    #[test]
    fn only_confirmed_bearings_and_arrivals_are_carried() {
        let mut h = History::default();
        let t = Report {
            kind: 9,
            event: 5,
            side: 1,
            ..initial()
        };
        assert!(h.publish(t));
        assert_eq!(lane_signal::decode(h.signal), Some((LEFT, 225)));
        assert!(h.publish(Report {
            kind: 2,
            event: 2,
            side: 3,
            ..t
        }));
        assert_eq!(lane_signal::decode(h.signal), Some((LEFT, 225)));
        let arrival = Report {
            kind: 39,
            event: 19,
            side: 3,
            step: 4,
            state_at: 5100,
            meters: 1700,
            measured: 5200,
            now: 5200,
            ..t
        };
        for bad in [
            Report {
                raw: false,
                ..arrival
            },
            Report {
                event: 5,
                ..arrival
            },
            Report {
                steps: 2,
                second_kind: 9,
                ..arrival
            },
        ] {
            assert!(!h.publish(bad));
        }
        assert!(h.publish(arrival));
        assert_eq!(h.signal, ARRIVAL);
        assert!(!h.order);
        assert!(h.publish(Report {
            kind: 47,
            event: 16,
            ..arrival
        }));
        assert_eq!(h.signal, 0);
    }
    #[test]
    fn a_reroute_does_not_inherit_an_unpaired_distance_increase() {
        let mut h = History::default();
        let previous = Report {
            meters: 100,
            ..initial()
        };
        assert!(h.publish(previous));
        assert!(h.publish(Report {
            now: 5500,
            measured: 5500,
            meters: 300,
            ..previous
        }));
        let road = Report {
            epoch: 2,
            step: 1,
            kind: 2,
            event: 2,
            side: 3,
            meters: 90,
            now: 5800,
            measured: 5800,
            state_at: 5790,
            ..previous
        };
        assert!(h.publish(road));
        assert!(h.publish(Report {
            step: 2,
            meters: 85,
            now: 6200,
            measured: 6200,
            state_at: 6190,
            ..road
        }));
        assert_eq!(h.family, STRAIGHT);
    }

    #[test]
    fn camera_and_renaming_cannot_renew_an_instruction() {
        let mut h = History::default();
        let t = initial();
        assert!(h.publish(t));
        assert_eq!(h.family, RIGHT);
        assert!(h.publish(Report {
            now: 6000,
            measured: 6000,
            step: 4,
            state_at: 5990,
            kind: 2,
            event: 2,
            side: 3,
            meters: 10,
            alert: true,
            ..t
        }));
        assert_eq!((h.step, h.meters, h.at), (3, 65, 5000));
        assert!(h.publish(Report {
            now: 7000,
            measured: 7000,
            step: 5,
            state_at: 6990,
            kind: 2,
            event: 2,
            side: 3,
            ..t
        }));
        assert_eq!((h.step, h.family, h.at), (3, RIGHT, 5000));
        assert!(!h.publish(Report {
            epoch: 2,
            alert: true,
            ..t
        }));
    }
    #[test]
    fn reject_unpaired_second_and_expired_distance() {
        let t = initial();
        let mut h = History::default();
        assert!(!h.publish(Report {
            steps: 2,
            second_kind: 33,
            ..t
        }));
        assert!(!h.publish(Report { now: 605001, ..t }));
        assert!(!h.publish(Report { raw: false, ..t }));
        assert!(h.publish(Report {
            now: 605000,
            kind: 33,
            event: 13,
            ..t
        }));
        assert_eq!(h.family, STRAIGHT);
    }
}
