// SPDX-License-Identifier: GPL-3.0-or-later
//! The optional Vehicle guidance slider controls this receiver's 101 PCM
//! only. Never write to the shared media mixer. One atomic word pairs the
//! active percentage with the native owner. A saved preference is restored
//! once, only after the next wireless S2 negotiation succeeds.
use core::sync::atomic::{AtomicU32, Ordering};

use super::Q15_GAINS;

// The audio callback touches only the first word. The second is a
// generation-tagged storage receipt for the developer log, never authority.
pub(crate) struct Guidance(AtomicU32, AtomicU32);

pub(crate) static LEVEL: Guidance = Guidance(AtomicU32::new(0), AtomicU32::new(0));

const BITS: u32 = 7;
const MASK: u32 = (1 << BITS) - 1;

fn ceiling(code: u8) -> Option<u32> {
    Some(match code {
        0 => 100,
        1 => 71,
        2 => 50,
        3 => 35,
        4 => 25,
        _ => return None,
    })
}

#[cfg(any(target_os = "android", test))]
fn record(level: u8) -> [u8; 4] {
    [b'N', 1, level, !level]
}

#[cfg(any(target_os = "android", test))]
fn decode(row: &[u8]) -> Option<u32> {
    let &[b'N', 1, level @ 25..=100, check] = row else { return None };
    (check == !level).then_some(u32::from(level))
}

#[cfg(target_os = "android")]
mod saved {
    use crate::arm::{files_dir, sys};
    use core::sync::atomic::{AtomicBool, Ordering};

    const FILE: &[u8] = b"danpung-nav.level";
    // Never hold the session or audio lock during file access. Only the
    // registered vehicle callback may persist a value, never a PCM hook.
    static BUSY: AtomicBool = AtomicBool::new(false);

    pub(super) fn load() -> Option<u32> {
        let mut dir = [0; 480];
        let len = files_dir(&mut dir);
        let path = sys::Path::join(dir.get(..len)?, FILE)?;
        let mut buf = [0; 5];
        let n = path.read_small(&mut buf)?;
        super::decode(buf.get(..n)?)
    }

    pub(super) fn publish(generation: u32, code: u8, value: i64) -> Option<i32> {
        BUSY.compare_exchange(false, true, Ordering::Acquire, Ordering::Relaxed).ok()?;
        let result = if crate::arm::panel_ready(generation) {
            super::LEVEL.value(generation, code, Some(value))
        } else {
            None
        };
        if let Some(level) = result {
            let mut dir = [0; 480];
            let len = files_dir(&mut dir);
            // Storage failure must not interrupt the mixer. Repeating the
            // same gesture still performs an independent write.
            let saved = dir.get(..len).is_some_and(|path|
                sys::replace(path, FILE, b".danpung-nav.level.tmp", &super::record(level as u8)));
            super::LEVEL.note(generation, if saved { 2 } else { 3 });
        }
        BUSY.store(false, Ordering::Release);
        result
    }
}

impl Guidance {
    #[cfg(any(target_os = "android", test))]
    pub(crate) fn restore(&self, generation: u32, level: u32) {
        if let Some(row) = generation.checked_mul(1 << BITS) {
            if row != 0 && (25..=100).contains(&level) {
                // Neither a subsequent write nor a replacement may be undone
                // by a late disk read or a repeated offer.
                if self.0.compare_exchange(row, row | level, Ordering::AcqRel, Ordering::Acquire).is_ok() {
                    self.note(generation, 1);
                }
            }
        }
    }

    #[cfg(any(target_os = "android", test))]
    pub(crate) fn start(&self, generation: u32) {
        // Exhaustion disables the control. Never truncate a session ID.
        let word = generation.checked_mul(1 << BITS).unwrap_or(0);
        self.1.store(word, Ordering::Release);
        self.0.store(word, Ordering::Release);
    }

    #[cfg(any(target_os = "android", test))]
    fn note(&self, generation: u32, store: u32) {
        let _ = self.1.fetch_update(Ordering::AcqRel, Ordering::Acquire, |old| {
            // A delayed restore must not supersede a live write receipt.
            if generation == 0 || old >> BITS != generation || (store == 1 && old & MASK != 0) {
                return None;
            }
            Some((old & !MASK) | store)
        });
    }

    pub(crate) fn receipt(&self, generation: u32) -> i32 {
        let row = self.1.load(Ordering::Acquire);
        if generation != 0 && row >> BITS == generation && self.generation() == generation {
            (row & MASK) as i32
        } else {
            0
        }
    }

    #[cfg(any(target_os = "android", test))]
    pub(crate) fn retire(&self, generation: u32) {
        let _ = self
            .0
            .fetch_update(Ordering::AcqRel, Ordering::Acquire, |row| {
                (row >> BITS == generation).then_some(0)
            });
    }

    fn value(&self, generation: u32, code: u8, write: Option<i64>) -> Option<i32> {
        let row = self.0.load(Ordering::Acquire);
        if generation == 0 || row >> BITS != generation {
            return None;
        }
        let limit = ceiling(code)?;
        let Some(value) = write else {
            let level = row & MASK;
            return Some(if level == 0 { limit } else { level.min(limit) } as i32);
        };
        if !(0..=100).contains(&value) {
            return None;
        }
        // Keep the existing -12 dB floor and the manager's saved upper
        // limit. A clipped request is echoed at the actual attainable level.
        let level = (value as u32).max(25).min(limit);
        self.0
            .compare_exchange(
                row,
                (row & !MASK) | level,
                Ordering::AcqRel,
                Ordering::Acquire,
            )
            .ok()?;
        Some(level as i32)
    }

    pub(super) fn generation(&self) -> u32 {
        self.0.load(Ordering::Acquire) >> BITS
    }

    pub(super) fn gain(&self, code: u8, generation: u32) -> i32 {
        let saved = Q15_GAINS
            .get(usize::from(code))
            .copied()
            .unwrap_or(Q15_GAINS[0]);
        let row = self.0.load(Ordering::Acquire);
        if generation == 0 || row >> BITS != generation {
            return saved;
        }
        let level = row & MASK;
        if level == 0 || level >= ceiling(code).unwrap_or(0) {
            return saved;
        }
        let temporary = (level as i32).saturating_mul(32_768).saturating_add(50) / 100;
        temporary.max(Q15_GAINS[4]).min(saved)
    }
}

// Reads may arrive while the first frame is pending. An actual write also
// requires the delivered S2 display and the same active generation.
pub(crate) fn access(generation: u32, flags: i32, write: i32, value: i64) -> Option<i32> {
    let request = match (flags, write, value) {
        (1 | 3, 0, 0) => None,
        (3, 1, n @ 0..=100) => Some(n),
        _ => return None,
    };
    let code = crate::mailbox()?.policy().ok()?.nav_db_code();
    #[cfg(target_os = "android")]
    if let Some(level) = request {
        return saved::publish(generation, code, level);
    }
    LEVEL.value(generation, code, request)
}

#[cfg(target_os = "android")]
pub(crate) fn bring_back(generation: u32) {
    if let Some(level) = saved::load() {
        LEVEL.restore(generation, level);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn saved_level_is_bounded_and_never_overwrites_a_newer_gesture() {
        let gain = Guidance(AtomicU32::new(0), AtomicU32::new(0));
        for n in 0..=255u8 {
            let mut data = record(n);
            assert_eq!(decode(&data), (25..=100).contains(&n).then_some(u32::from(n)));
            data[3] ^= 1;
            assert_eq!(decode(&data), None);
        }
        for data in [&[][..], b"N", b"N\x01Z", b"N\x02Z\xa5", b"N\x01Z\xa5x"] {
            assert_eq!(decode(data), None);
        }
        gain.start(1);
        assert_eq!(gain.receipt(1),0);
        gain.restore(1, 84);
        assert_eq!(gain.receipt(1),1);
        gain.note(1,3);
        gain.note(1,1);
        assert_eq!(gain.receipt(1),3);
        gain.note(1,2);
        assert_eq!(gain.receipt(1),2);
        assert_eq!(gain.value(1, 0, None), Some(84));
        assert_eq!(gain.value(1, 3, None), Some(35));
        assert_eq!(gain.value(1, 0, Some(51)), Some(51));
        gain.restore(1, 90);
        assert_eq!(gain.value(1, 0, None), Some(51));
        gain.retire(1);
        gain.restore(1, 90);
        assert_eq!(gain.generation(), 0);
        assert_eq!(gain.receipt(1),0);
        gain.start(2);
        gain.note(1,3);
        assert_eq!(gain.receipt(2),0);
        gain.restore(1, 90);
        assert_eq!(gain.value(2, 0, None), Some(100));
        gain.restore(2, 51);
        assert_eq!(gain.value(2, 0, None), Some(51));
        assert_eq!(gain.gain(0, 1), 32768);
    }

    #[test]
    fn guidance_is_scoped_to_one_generation_with_saved_cap_and_floor() {
        let gain = Guidance(AtomicU32::new(0), AtomicU32::new(0));
        assert_eq!(gain.value(17, 0, Some(50)), None);
        gain.start(17);
        assert_eq!(gain.value(17, 0, None), Some(100));
        assert_eq!(gain.value(17, 0, Some(50)), Some(50));
        assert_eq!(gain.gain(0, gain.generation()), 16384);
        assert_eq!(gain.value(17, 3, None), Some(35));
        assert_eq!(gain.gain(3, gain.generation()), Q15_GAINS[3]);
        for n in [-1, 101, i64::MIN, i64::MAX] {
            assert_eq!(gain.value(17, 0, Some(n)), None);
        }
        assert_eq!(gain.gain(0, gain.generation()), 16384);
        assert_eq!(gain.value(17, 0, Some(0)), Some(25));
        assert_eq!(gain.gain(0, gain.generation()), Q15_GAINS[4]);
        gain.start(18);
        assert_eq!(gain.value(17, 0, Some(50)), None);
        assert_eq!(gain.gain(0, gain.generation()), 32768);
        assert_eq!(gain.value(18, 0, Some(35)), Some(35));
        assert_eq!(gain.gain(0, 17), 32768); // a retiring stream cannot follow the new phone
        assert_eq!(gain.gain(0, 0), 32768);
        assert_eq!(gain.gain(0, 18), 11469);
        gain.retire(17);
        assert_eq!(gain.value(18, 1, Some(100)), Some(71));
        assert_eq!(gain.gain(1, gain.generation()), Q15_GAINS[1]);
        gain.retire(18);
        assert_eq!(gain.value(18, 1, None), None);
        for id in [0, u32::MAX, (1 << 25) + 1] {
            gain.start(id);
            assert_eq!(gain.value(id, 0, Some(25)), None);
            assert_eq!(gain.value(1, 0, Some(25)), None);
        }
    }
}
