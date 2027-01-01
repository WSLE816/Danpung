// SPDX-License-Identifier: GPL-3.0-or-later
//! Adapter-owned WPA2 AP. See docs/technical/wireless-provider.md.
//! The root service owns DHCP and the offer. No password enters this module.
use super::{channel, usable, Fields, Output, READY, TRANSITION};

const KEEP: i32 = 0;
const CROSS_CHECK: i32 = 1;
const REQUIRE_KERNEL: i32 = 2;

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, age: i64, uptime: i64) -> i32 {
    match op {
        // lstat directory, lstat file, fstat opened descriptor. No links,
        // writable parents or offers left over from an earlier boot.
        422 => i32::from(
            a == 0
                && match d {
                    0 => b & 0o177022 == 0o040000,
                    1 => {
                        b == 0o100600
                            && c == 1
                            && uptime >= 0
                            && (-2..=uptime.saturating_add(2)).contains(&age)
                    }
                    _ => false,
                },
        ),
        // Name alone is not a signal. Respect native wlan0 and an existing
        // verified AP. Never use a handoff to override conflicting evidence.
        423 => match (a, b) {
            (_, x) if x & 3 != 3 || x & 4 != 0 => KEEP,
            (READY, 11) => CROSS_CHECK,
            (3 | 4, 3) => REQUIRE_KERNEL,
            _ => KEEP,
        },
        // Verify again after acquiring the radio. Config, file identity
        // and link identity must be stable even on the first sample.
        424 => {
            if a == 7 && b == 0 {
                READY
            } else {
                TRANSITION
            }
        }
        _ => -1,
    }
}

// The same code validates a hostapd cross-check and a directly attested
// adapter. A direct offer requires nl80211 evidence of AP mode on this
// exact physical interface. Neither mode treats the name as AP evidence.
pub(super) fn verify(
    flags: i32,
    prefix: i32,
    index: i32,
    data: &[u8],
    out: &mut Output,
) -> Option<()> {
    let [iface, name, hw, host, id, seen_name, seen_hw, freq, ifindex, source, address, subnet, reported] =
        Fields::read::<13>(data)?;
    let id = id?;
    let (head, tail) = super::split_last(id, b'/')?;
    let expected = ifindex?;
    if iface? != "tether"
        || !usable("tether", name?, hw?, host?, id, prefix)
        || id.encode_utf16().count() > 250
        || head.is_empty()
        || index <= 0
        || tail != expected
        || expected.starts_with('0')
        || !expected.bytes().all(|c| c.is_ascii_digit())
        || expected.parse::<i32>().ok()? != index
        || seen_name? != name?
        || !hw?.eq_ignore_ascii_case(seen_hw?)
    {
        return None;
    }
    let mhz = freq?.parse::<i32>().ok()?;
    let ch = channel(mhz)?;
    // The adapter, its known host and the live kernel are separate
    // witnesses. Accept exactly one independent source for this sample.
    // No password is copied. Only validation and equality bits enter JNI.
    match flags {
        7 if head == "xap"
            && source? == "3"
            && address? == "0"
            && subnet.is_none()
            && reported.is_none() => {}
        27 if source? == "tether"
            && address? == host?
            && subnet?.parse::<i32>().ok()? == prefix
            && reported?.parse::<i32>().ok()? == ch => {}
        _ => return None,
    }
    out.int(mhz)?;
    out.int(ch)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_mode_current_boot_and_unambiguous_source() {
        for uid in [0, 1000, 1010, -1] {
            for mode in 0..=0o7777 {
                assert_eq!(
                    decide(422, uid, 0o100000 | mode, 1, 1, 5, 9),
                    i32::from(uid == 0 && mode == 0o600)
                );
            }
        }
        for mode in [0o120600, 0o40600, 0o140600, 0o010600] {
            assert_eq!(decide(422, 0, mode, 1, 1, 0, 0), 0);
        }
        for (age, boot) in [(40, 30), (-3, 5), (0, -1), (i64::MAX, 1)] {
            assert_eq!(decide(422, 0, 0o100600, 1, 1, age, boot), 0);
        }
        assert_eq!(decide(422, 0, 0o100600, 2, 1, 1, 9), 0);
        assert_eq!(decide(422, 0, 0o040755, 0, 0, 0, 0), 1);
        for mode in [0o040757, 0o040770, 0o041777, 0o120755] {
            assert_eq!(decide(422, 0, mode, 0, 0, 0, 0), 0);
        }
        for status in -1..=11 {
            for facts in 0..16 {
                let result = decide(423, status, facts, 0, 0, 0, 0);
                assert_eq!(result == CROSS_CHECK, status == READY && facts == 11);
                assert_eq!(
                    result == REQUIRE_KERNEL,
                    matches!(status, 3 | 4) && facts == 3
                );
            }
        }
        for stable in 0..8 {
            for conflict in 0..8 {
                assert_eq!(
                    decide(424, stable, conflict, 0, 0, 0, 0) == READY,
                    stable == 7 && conflict == 0
                );
            }
        }
    }
}
