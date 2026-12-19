// SPDX-License-Identifier: GPL-3.0-or-later
//! DATC notifications can precede the VR display cache. Only protect the
//! outgoing display from a return to the exact preceding value. All command
//! checks and confirmations continue to use the unmodified OEM readings.
use super::{ClimateStateCore, Duration, Instant, Words, DEMAND_TTL};
use crate::climate::domain;
use d_climate_wire::{
    dcc4::{word, HVAC_ON},
    ListenerEventKind as Event,
};

// Allow one slow panel update (tested with up to 600 ms skew). The first
// later read settles the value, even if the panel and VR still disagree.
const SETTLE: Duration = Duration::from_millis(700);

#[derive(Clone, Copy)]
struct Change {
    from: i32,
    to: i32,
    at: Instant,
}

#[derive(Default)]
pub(super) struct Feedback {
    fan: Option<Change>,
    vent: Option<Change>,
}

impl Feedback {
    pub(super) fn receive(
        &mut self,
        core: &mut ClimateStateCore,
        event: Event,
        values: [i32; 8],
        now: Instant,
    ) {
        let (pending, field, valid) = match event {
            Event::DatcFan => (&mut self.fan, word::FAN, 1..=8),
            Event::DatcMode => (&mut self.vent, word::VENT_MODE, 1..=3),
            _ => {
                core.listener(event, values);
                if event == Event::DatcClimate && values[0] != 1 {
                    *self = Self::default();
                }
                return;
            }
        };
        let before = core.words(0);
        let from = Self::shown(*pending, before[field], now);
        core.listener(event, values);
        let to = core.words(0)[field];
        if before[word::OPERABLE] & HVAC_ON == 0 || !valid.contains(&to) || !valid.contains(&from) {
            *pending = None;
        } else if from != to {
            *pending = Some(Change { from, to, at: now });
        }
        // Identical callbacks do not extend the window.
    }

    pub(super) fn reconcile(
        &mut self,
        core: &ClimateStateCore,
        flag: i32,
        background: bool,
        now: Instant,
    ) {
        if self.fan.is_none() && self.vent.is_none() {
            return;
        }
        let (pending, field) = match flag {
            domain::ON => {
                if core.words(0)[word::OPERABLE] & HVAC_ON == 0 {
                    *self = Self::default();
                }
                return;
            }
            domain::FAN => (&mut self.fan, word::FAN),
            domain::VENT => (&mut self.vent, word::VENT_MODE),
            _ => return,
        };
        if let Some(change) = *pending {
            if !background
                || now.saturating_duration_since(change.at) >= SETTLE
                || core.words(0)[field] != change.from
            {
                *pending = None;
            }
        }
    }

    fn shown(pending: Option<Change>, value: i32, now: Instant) -> i32 {
        match pending {
            Some(c) if c.from == value && now.saturating_duration_since(c.at) < DEMAND_TTL => c.to,
            _ => value,
        }
    }

    pub(super) fn display(&self, words: &mut Words, now: Instant) {
        if words[word::OPERABLE] & HVAC_ON == 0 {
            return;
        }
        words[word::FAN] = Self::shown(self.fan, words[word::FAN], now);
        words[word::VENT_MODE] = Self::shown(self.vent, words[word::VENT_MODE], now);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::climate::domain::{Call, DetectedCache};
    use d_climate_wire::MethodId;

    fn observed() -> (Feedback, ClimateStateCore, Instant) {
        let mut core = ClimateStateCore::new(DetectedCache::default());
        core.bridge(u64::MAX, 255);
        core.listener(Event::DatcClimate, [1, 0, 1, 1, 1, 0, 0, 0]);
        core.listener(Event::DatcMode, [1; 8]);
        let mut f = Feedback::default();
        let now = Instant::now();
        f.receive(&mut core, Event::DatcMode, [3; 8], now);
        (f, core, now)
    }

    fn get(
        f: &mut Feedback,
        core: &mut ClimateStateCore,
        value: f32,
        bg: bool,
        now: Instant,
    ) -> i32 {
        let call = Call::new(MethodId::GetVrClimateStatus, &[domain::VENT]);
        core.read(&call, value.to_bits() as i32);
        f.reconcile(core, domain::VENT, bg, now);
        let mut w = core.words(0);
        f.display(&mut w, now);
        w[word::VENT_MODE]
    }

    #[test]
    fn stale_display_does_not_modify_command_state_or_extend_on_duplicates() {
        let (mut f, mut core, t) = observed();
        assert_eq!(get(&mut f, &mut core, 1.0, true, t), 3);
        assert_eq!(core.words(0)[word::VENT_MODE], 1);
        f.receive(&mut core, Event::DatcMode, [3; 8], t + SETTLE / 2);
        assert_eq!(get(&mut f, &mut core, 1.0, true, t + SETTLE), 1);
        assert!(f.vent.is_none());
        let (mut f, mut core, t) = observed();
        assert_eq!(get(&mut f, &mut core, 1.0, true, t), 3);
        let mut words = core.words(0);
        f.display(&mut words, t + DEMAND_TTL);
        assert_eq!(words[word::VENT_MODE], 1);
    }

    #[test]
    fn power_loss_does_not_restore_an_old_panel_hold_on_restart() {
        for power in [2.0_f32, f32::NAN] {
            let (mut f, mut core, t) = observed();
            assert_eq!(get(&mut f, &mut core, 1.0, true, t), 3);
            for v in [power, 1.0] {
                let call = Call::new(MethodId::GetVrClimateStatus, &[domain::ON]);
                core.read(&call, v.to_bits() as i32);
                f.reconcile(&core, domain::ON, true, t);
                let mut w = core.words(0);
                f.display(&mut w, t);
                assert_eq!(w[word::VENT_MODE], 1);
            }
        }
    }

    #[test]
    fn confirmation_invalid_value_third_value_and_matching_read_end_the_hold() {
        for (value, background, expect) in [
            (1.0, false, 1),
            (f32::NAN, true, -1),
            (2.0, true, 2),
            (3.0, true, 3),
            (4.0, true, 4),
        ] {
            let (mut f, mut core, t) = observed();
            assert_eq!(get(&mut f, &mut core, value, background, t), expect);
            assert_eq!(get(&mut f, &mut core, 1.0, true, t), 1);
        }
    }
}
