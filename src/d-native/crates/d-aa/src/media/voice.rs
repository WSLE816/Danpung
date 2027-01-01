// SPDX-License-Identifier: GPL-3.0-or-later
//! One PCM lead-in when the navigation AudioTrack is drained. This runs
//! after AAC decoding and immediately before the OEM write. Do not touch
//! the packet, ACK, timestamps, music or calls. No polling or sleep.
use core::sync::atomic::{AtomicU32, Ordering::Relaxed};
use d_common::voice::LEAD_MS;

pub(super) const PCM_BIT: u8 = 2;
pub(super) const AAC_BIT: u8 = 4;
pub(super) const fn bit(service: u32) -> u8 {
    match service {
        5 => PCM_BIT,
        21 => AAC_BIT,
        _ => 0,
    }
}

const RATE: u32 = 16_000;
const SAMPLES: usize = (LEAD_MS * RATE / 1000) as usize;

pub(super) struct Stats {
    // The entire object starts at zero so the loader supplies the silence
    // in .bss without storing PCM in the file or on the audio stack.
    quiet: [u16; SAMPLES],
    filled: AtomicU32,
    warm: AtomicU32,
    missed: AtomicU32,
}

impl Stats {
    pub(super) const fn new() -> Self {
        Self {
            quiet: [0; SAMPLES],
            filled: AtomicU32::new(0),
            warm: AtomicU32::new(0),
            missed: AtomicU32::new(0),
        }
    }
    pub(super) fn clear(&self) {
        self.filled.store(0, Relaxed);
        self.warm.store(0, Relaxed);
        self.missed.store(0, Relaxed);
    }
    pub(super) fn values(&self) -> [i32; 4] {
        let [filled, warm, missed] = [&self.filled, &self.warm, &self.missed]
            .map(|a| a.load(Relaxed).min(i32::MAX as u32) as i32);
        [LEAD_MS as i32, filled, warm, missed]
    }

    pub(super) fn prime(
        &self,
        service: u32,
        format: [u32; 4],
        bytes: u32,
        depth: impl FnOnce() -> i32,
        write: impl FnOnce(&[u16]) -> i32,
    ) {
        // AudioPlayer: stream 14, 16 kHz, mono mask 1, signed PCM16.
        // Both declared AA voice formats have this decoded layout.
        if bit(service) == 0 || format != [14, RATE, 1, 1] || bytes == 0 || bytes & 1 != 0 {
            return;
        }
        match depth() {
            0 => {}
            1..=160000 => {
                self.warm.fetch_add(1, Relaxed);
                return;
            }
            _ => {
                self.missed.fetch_add(1, Relaxed);
                return;
            }
        }
        // One bounded write only. Never retry over the start of the prompt.
        let result = write(&self.quiet);
        let counter = if result == core::mem::size_of_val(&self.quiet) as i32 {
            &self.filled
        } else {
            &self.missed
        };
        counter.fetch_add(1, Relaxed);
    }
}

pub(super) static STATS: Stats = Stats::new();

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn every_drained_queue_including_short_warnings_gets_a_lead_in() {
        for service in [5, 21] {
            let stats = Stats::new();
            let mut written = std::vec::Vec::new();
            // Two adjacent callbacks need separate prefixes if the speaker
            // consumed the first warning in between.
            for depth in [0, 2048, 64, 1, 0, 0, 12, 0] {
                stats.prime(
                    service,
                    [14, RATE, 1, 1],
                    2,
                    || depth,
                    |samples| {
                        assert!(samples.iter().all(|&n| n == 0));
                        written.push(samples.len());
                        core::mem::size_of_val(samples) as i32
                    },
                );
            }
            assert_eq!(written, [1600; 4]);
            assert_eq!(stats.values(), [100, 4, 4, 0]);
            stats.clear();
            assert_eq!(stats.values(), [100, 0, 0, 0]);
        }
    }

    #[test]
    fn failed_or_short_prefix_is_not_replayed_over_a_warm_track() {
        for status in [-1, 0, 2, 3198, 3202] {
            let stats = Stats::new();
            let mut calls = 0;
            for depth in [0, 1, 160000] {
                stats.prime(
                    5,
                    [14, RATE, 1, 1],
                    128,
                    || depth,
                    |samples| {
                        calls += 1;
                        assert_eq!(samples.len(), 1600);
                        status
                    },
                );
            }
            assert_eq!(calls, 1);
            assert_eq!(stats.values(), [100, 0, 2, 1]);
        }
    }

    #[test]
    fn voice_excludes_other_streams_bad_buffers_and_never_retries_over_the_original() {
        let stats = Stats::new();
        for service in [0, 1, 4, 6, 7, 20, 22, 255] {
            stats.prime(service, [14, RATE, 1, 1], 2, || -1, |_| -1);
        }
        for data in [
            [3, RATE, 1, 1],
            [14, 48000, 1, 1],
            [14, RATE, 3, 1],
            [14, RATE, 1, 2],
        ] {
            stats.prime(5, data, 2, || -1, |_| -1);
        }
        for b in [0, 1, 3] {
            stats.prime(21, [14, RATE, 1, 1], b, || -1, |_| -1);
        }
        assert_eq!(stats.values(), [100, 0, 0, 0]);
        for depth in [-1, 0, 0, 0, 10] {
            stats.prime(5, [14, RATE, 1, 1], 512, || depth, |_| 2);
        }
        assert_eq!(stats.values(), [100, 0, 1, 4]);
    }
}
