// SPDX-License-Identifier: GPL-3.0-or-later
//! Reduced observations for AA touch diagnostics. The rate limits run
//! independently of touch forwarding, per displayed session.
use d_kitkat_rt::{record, words::Record};
const RESET: i32 = 80;
const GENERATION: i32 = 81;
const REPLAY: i32 = 82;
const FLUSH: i32 = 83;
const EVENT: i32 = 84;
const IDLE: i32 = 5000;
const CAP: i32 = 99_999_999;
const PRIOR: i32 = 1;
const SNAP: i32 = 2;
const SAMPLE: i32 = 4;
const SUMMARY: i32 = 8;
const SAVE: i32 = 16;
record!(Touch {
    seq: i32,
    events: i32,
    at: i64,
    range: [i32; 8],
    clips: i32,
    hits: i32,
    flushed: i32,
    samples: i32,
    summaries: i32,
    first_up: bool,
    saved: i32
});
// 0..6 previous idle row, 7..13 latest snapshot, 14 event sequence,
// 15..25 periodic summary, 26 delay. The final 20 words belong to this session.
impl Touch {
    fn sequence(&mut self) -> i32 {
        self.seq = if self.seq >= CAP {
            1
        } else {
            self.seq.saturating_add(1)
        };
        self.seq
    }
    fn delay(&self, now: i64) -> i32 {
        let dt = now.saturating_sub(self.at);
        if (0..i64::from(IDLE)).contains(&dt) {
            IDLE.saturating_sub(dt as i32)
        } else {
            0
        }
    }
    fn snapshot(&mut self, row: &mut [i32]) -> Option<()> {
        let slot = row.first_chunk_mut::<7>()?;
        let [_, _, _, _, x0, x1, y0, y1] = self.range;
        *slot = [
            self.sequence(),
            self.events.min(CAP),
            x0,
            x1,
            y0,
            y1,
            self.hits.min(CAP),
        ];
        self.saved = self.events;
        Some(())
    }
    fn update(&mut self, v: &mut [i32; 28], now: i64) -> Option<i32> {
        let [action, flags, on, r0, r1, r2, r3, r4, r5, r6, r7, ..] = *v;
        let mut plan = 0;
        if self.events > self.flushed && self.at > 0 && self.delay(now) == 0 {
            self.flushed = self.events;
            self.snapshot(v)?;
            plan |= PRIOR;
        }
        self.at = now.max(1);
        for (i, (dst, x)) in self
            .range
            .iter_mut()
            .zip([r0, r1, r2, r3, r4, r5, r6, r7])
            .enumerate()
        {
            if self.events == 0 || if i & 1 == 0 { x < *dst } else { x > *dst } {
                *dst = x
            }
        }
        self.events = self.events.saturating_add(1);
        if flags & 1 != 0 {
            self.clips = self.clips.saturating_add(1)
        }
        let pointer = matches!(action, 0 | 1 | 5 | 6);
        if pointer && flags & 2 != 0 {
            self.hits = self.hits.saturating_add(1)
        }
        let periodic = self.events % 30 == 0;
        if pointer || action == 3 {
            self.snapshot(v.get_mut(7..)?)?;
            plan |= SNAP;
            v[26] = IDLE;
            let first = matches!(action, 1 | 6) && !self.first_up;
            self.first_up |= first;
            if first || periodic || plan & PRIOR != 0 {
                plan |= SAVE;
            }
            if matches!(action, 0 | 1) && on != 0 && self.samples < 5 {
                self.samples = self.samples.saturating_add(1);
                v[14] = self.sequence();
                plan |= SAMPLE;
            }
        }
        if periodic && on != 0 && self.summaries < 64 {
            self.summaries = self.summaries.saturating_add(1);
            v[15] = self.sequence();
            v[16] = self.events.min(CAP);
            self.range.put(&mut v.get_mut(17..)?.iter_mut())?;
            v[25] = self.clips.min(CAP);
            plan |= SUMMARY;
        }
        Some(plan)
    }
}
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    if v.len() != 48 {
        return None;
    }
    let (io, state) = v.split_first_chunk_mut::<28>()?;
    let mut trace = Touch::get(&mut state.iter())?;
    let mut plan = 0;
    match op {
        RESET => {
            trace = Touch {
                seq: trace.seq,
                ..Touch::default()
            }
        }
        GENERATION => {
            trace.samples = 0;
            trace.summaries = 0;
        }
        REPLAY => trace.flushed = trace.flushed.max(trace.saved),
        FLUSH => {
            if trace.events > trace.flushed && (aux != 0 || trace.at > 0) {
                io[26] = if aux == 0 { trace.delay(now) } else { 0 };
                if io[26] == 0 {
                    trace.flushed = trace.events;
                    trace.snapshot(io)?;
                    plan = 1;
                } else {
                    plan = 2;
                }
            }
        }
        EVENT => plan = trace.update(io, now)?,
        _ => return None,
    }
    trace.put(&mut state.iter_mut())?;
    Some(plan)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn event(v: &mut [i32], action: i32, now: i64) -> i32 {
        v[..11].copy_from_slice(&[action, 3, 1, 0, 1, 2, 3, 4, 5, 6, 7]);
        dispatch(EVENT, v, now, 0).unwrap()
    }
    #[test]
    fn postponed_flushes_first_release_and_rollbacks() {
        let mut v = [0; 48];
        assert_eq!(event(&mut v, 0, 0), SNAP | SAMPLE);
        assert_eq!(event(&mut v, 1, 7), SNAP | SAMPLE | SAVE);
        assert_eq!(event(&mut v, 6, 10), SNAP);
        assert_eq!(dispatch(FLUSH, &mut v, 5009, 0), Some(2));
        assert_eq!(v[26], 1);
        assert_eq!(dispatch(FLUSH, &mut v, 5010, 0), Some(1));
        assert_eq!(&v[..7], &[6, 3, 4, 5, 6, 7, 3]);
        assert_eq!(dispatch(FLUSH, &mut v, 5011, 1), Some(0));
        assert_eq!(event(&mut v, 2, 5100), 0);
        assert_eq!(event(&mut v, 3, 100), PRIOR | SNAP | SAVE);
        assert_eq!(dispatch(REPLAY, &mut v, 110, 0), Some(0));
        assert_eq!(dispatch(FLUSH, &mut v, 8200, 0), Some(0));
    }
    #[test]
    fn idle_after_move_and_log_generation_keep_the_same_counters() {
        let mut v = [0; 48];
        v[..11].copy_from_slice(&[0, 3, 0, 0, 1, 2, 3, 4, 5, 6, 7]);
        assert_eq!(dispatch(EVENT, &mut v, 1, 0), Some(SNAP));
        assert_eq!(event(&mut v, 2, 50), 0);
        assert_eq!(dispatch(REPLAY, &mut v, 70, 0), Some(0));
        assert_eq!(dispatch(FLUSH, &mut v, 71, 1), Some(1));
        assert_eq!(&v[..7], &[2, 2, 4, 5, 6, 7, 1]);
        assert_eq!(dispatch(FLUSH, &mut v, 80, 1), Some(0));
        for n in 0..48 {
            assert_eq!(dispatch(EVENT, &mut v[..n], 100, 0), None);
        }
    }

    #[test]
    fn five_samples_and_sixty_four_summaries_per_generation() {
        let mut v = [0; 48];
        for i in 1..=2101 {
            let plan = event(&mut v, 0, i);
            assert_eq!(plan & SAMPLE != 0, i <= 5);
            assert_eq!(plan & SUMMARY != 0, i % 30 == 0 && i <= 64 * 30);
        }
        assert_eq!(dispatch(GENERATION, &mut v, 2101, 0), Some(0));
        assert_eq!(event(&mut v, 1, 2102), SNAP | SAMPLE | SAVE);
        assert_eq!(v[8], 2102);
        assert_eq!(dispatch(RESET, &mut v, 2102, 0), Some(0));
        assert_eq!(event(&mut v, 1, 2103), SNAP | SAMPLE | SAVE);
        assert_eq!(v[8], 1);
    }
}
