// SPDX-License-Identifier: GPL-3.0-or-later
//! Wireless ping expiry. A queued PCM STOP joins the player before delivering
//! the callback. V039/V040 wait 200 ms after AudioTrack start before checking
//! quit. Share one bound between the two readers and never wait on ourselves.
//! The Java monitor owns the buffer and scopes it to one receiver array.

const LIMIT_NS: i64 = 200_000_000;
#[inline(never)]
pub(super) fn step(op: i32, words: &mut [i32], thread: i64, elapsed: i64) -> Option<i32> {
    if words.len() != 8 {
        return None;
    }
    let [index, id, rest @ ..] = words else {
        return None;
    };
    let slots: &mut [[i32; 3]; 2] = rest.as_chunks_mut::<3>().0.try_into().ok()?;
    if op == 194 {
        if (thread, elapsed) != (2, 2) {
            return Some(0);
        }
        slots.fill([0; 3]);
        return Some(1);
    }
    if op == 197 {
        if thread <= 0 {
            return None;
        }
        let pending = slots.iter().any(|&[_, lo, hi]| {
            let tid = i64::from(hi) << 32 | i64::from(lo as u32);
            tid != 0 && tid != thread
        });
        if !pending {
            return Some(0);
        }
        if !(0..LIMIT_NS).contains(&elapsed) {
            return Some(-2);
        }
        return Some((LIMIT_NS.wrapping_sub(elapsed) as u32).div_ceil(1_000_000) as i32);
    }
    let slot = slots.get_mut(*index as usize)?;
    if op == 195 && *id >= 0 && thread > 0 {
        *slot = [*id, thread as i32, (thread >> 32) as i32];
    } else if op == 196 && slot[0] == *id && (slot[1] != 0 || slot[2] != 0) {
        *slot = [0; 3];
    } else {
        return Some(0);
    }
    Some(1)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_the_matching_playback_releases_the_other_thread() {
        let mut words = [-1; 8];
        let tid = 0x1_0000_0007;
        for mode in [-1, 0, 1, 3] {
            assert_eq!(step(194, &mut words, mode, 2), Some(0));
        }
        assert_eq!(words, [-1; 8]);
        assert_eq!(step(194, &mut words, 2, 2), Some(1));
        for index in 0..=1 {
            words[0] = index;
            words[1] = 13;
            assert_eq!(step(195, &mut words, tid, 0), Some(1));
            words[1] = 16;
            assert_eq!(step(195, &mut words, tid, 0), Some(1));
            words[1] = 13;
            assert_eq!(step(196, &mut words, 0, 0), Some(0));
        }
        for (ns, ms) in [
            (-1, -2),
            (0, 200),
            (1, 200),
            (1_000_000, 199),
            (199_999_999, 1),
            (LIMIT_NS, -2),
            (i64::MAX, -2),
        ] {
            assert_eq!(step(197, &mut words, tid, ns), Some(0));
            assert_eq!(step(197, &mut words, 7, ns), Some(ms));
        }
        words[1] = 16;
        assert_eq!(step(196, &mut words, 0, 0), Some(1));
        assert_eq!(step(197, &mut words, 7, 0), Some(200));
        words[0] = 0;
        assert_eq!(step(196, &mut words, 0, 0), Some(1));
        assert_eq!(step(197, &mut words, 7, 0), Some(0));
        for n in 0..=10 {
            assert_eq!(step(194, &mut [0; 10][..n], 2, 2).is_some(), n == 8);
        }
    }
}
