// SPDX-License-Identifier: GPL-3.0-or-later
//! Sender-side DCP2 decisions, shared by DiPO's worker and the climate bridge.
use super::{
    DiagProfile, Policy, APPEARANCE_POLICY_MASK, BENCH_WIRE_SHIFT, CLIMATE, DCP2,
    DIAG_PROFILE_SHIFT, FLAG_SYNC_MAIN_MAP, SPLIT, STANDARD_GUARD, THEME, THEME_GUARD,
};

pub(crate) const CODE: i32 = DCP2 as i32;

fn sync_main_map(profile: DiagProfile, appearance: i32, mode: i32) -> bool {
    match profile {
        DiagProfile::SignalOnly => false,
        DiagProfile::CenterAppearance => matches!(appearance, 1 | 2),
        _ => matches!(appearance, 1 | 2) || (appearance == 0 && matches!(mode, 1 | 2)),
    }
}

// Bit 0 on input denotes a bound Android owner. Bit 0 on the wire is
// reserved for the panel type, which comes from the display probe alone.
pub(crate) fn session(inputs: i32, display: i32, profile: i32, appearance: i64) -> Option<i32> {
    let bits = u16::try_from(inputs).ok()?;
    let profile = DiagProfile::from_code(u8::try_from(profile).ok()?)?;
    let appearance = i32::try_from(appearance).ok()?;
    let mode = if bits & (1 | CLIMATE | STANDARD_GUARD) != (1 | CLIMATE) {
        0
    } else if bits & (THEME | THEME_GUARD) == THEME {
        2
    } else {
        1
    };
    let mut flags = u16::try_from(display).ok()?
        | (bits & (CLIMATE | THEME | STANDARD_GUARD | THEME_GUARD | SPLIT));
    if sync_main_map(profile, appearance, mode) {
        flags |= FLAG_SYNC_MAIN_MAP;
    }
    Some((mode << 16) | i32::from(flags))
}

pub(crate) fn sync_default(appearance: i32, mode: i32) -> bool {
    sync_main_map(DiagProfile::Ddp, appearance, mode)
}

/// A normal refresh may re-sample changed input. A 7135 event belongs to
/// one connection, even if the new connection happens to use the same mode.
/// Never publish an older completion into a slot committed by a nested sync.
pub(crate) fn publication(stage: i32, event: i32, flags: i32, expected: i64, live: i64) -> Option<i32> {
    if !(0..=2).contains(&event) || !(0..=2).contains(&stage) || flags & !3 != 0 {
        return None;
    }
    if event != 0 && (expected == 0 || expected != live) {
        return Some(0);
    }
    if flags & 1 == 0 {
        return Some(if stage == 0 { 2 } else { 0 });
    }
    Some(i32::from(stage != 1 || event != 0 || flags & 2 == 0))
}

pub(crate) fn header(fields: &[i32], frame_len: i32) -> Option<[u8; 24]> {
    let &[mode, policy, bench, diag, night, caps, width, flags, mm_w, mm_h, event, pref] = fields
    else {
        return None;
    };
    if !(24..=504).contains(&frame_len)
        || !(0..=i32::from(APPEARANCE_POLICY_MASK)).contains(&policy)
        || !(0..=3).contains(&bench)
    {
        return None;
    }
    let profile = DiagProfile::from_code(u8::try_from(diag).ok()?)?;
    let [a, b, c, d] = DCP2.to_le_bytes();
    let [e, f, g, h] = caps.to_le_bytes();
    let [w0, w1] = (width.clamp(0, 65535) as u16).to_le_bytes();
    let [f0, f1] = u16::try_from(flags).ok()?.to_le_bytes();
    let [x0, x1] = u16::try_from(mm_w).ok()?.to_le_bytes();
    let [y0, y1] = u16::try_from(mm_h).ok()?.to_le_bytes();
    let appearance =
        policy as u8 | (bench as u8) << BENCH_WIRE_SHIFT | profile.code() << DIAG_PROFILE_SHIFT;
    let mut bytes = [
        a,
        b,
        c,
        d,
        2,
        u8::try_from(mode).ok()?,
        appearance,
        i8::try_from(night).ok()? as u8,
        e,
        f,
        g,
        h,
        w0,
        w1,
        f0,
        f1,
        x0,
        x1,
        y0,
        y1,
        u8::try_from(event).ok()?,
        i8::try_from(pref).ok()? as u8,
        0,
        0,
    ];
    // Check the complete header against the receiver before publishing it.
    // Android appends the UTF-8 directory, which the receiver checks on input.
    Policy::parse(&bytes).ok()?;
    let len = u16::try_from(frame_len.checked_sub(24)?).ok()?;
    bytes[22..].copy_from_slice(&len.to_le_bytes());
    Some(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_rebind_drops_events_but_a_new_policy_can_refresh_the_same_channel() {
        for event in 0..=2 {
            for phase in 0..=2 {
                for flags in 0..4 {
                    for (expected,live) in [(0,0),(1,0),(2,1),(2,2),(i64::MAX,i64::MAX)] {
                        let result=publication(phase,event,flags,expected,live);
                        if event>0 && (expected==0 || expected!=live) {
                            assert_eq!(result,Some(0));
                        } else if flags&1==0 {
                            assert_eq!(result,Some(if phase==0 {2} else {0}));
                        } else {
                            let suppress = phase==1 && event==0 && flags&2!=0;
                            assert_eq!(result,Some(i32::from(!suppress)));
                        }
                    }
                }
            }
        }
        assert_eq!(publication(3,0,1,0,0),None);
        assert_eq!(publication(1,3,1,0,0),None);
    }

    #[test]
    fn session_flags_match_vehicle_binding_and_map_policy() {
        for bits in 0..64 {
            for profile in 0..=6 {
                for appearance in 0..=2 {
                    let output = session(bits, 1, profile, appearance).unwrap();
                    let mode = if bits & 11 != 3 {
                        0
                    } else if bits & 20 == 4 {
                        2
                    } else {
                        1
                    };
                    let map = profile != 5 && (appearance != 0 || (profile != 6 && mode != 0));
                    assert_eq!(output >> 16, mode);
                    assert_eq!(output & 63, bits | 1);
                    assert_eq!(output & 0x8000 != 0, map);
                }
            }
        }
    }

    #[test]
    fn exact_fields_and_length_before_encoding() {
        let row = [2, 2, 3, 6, -1, -1, 70000, 63, 1, 65535, 2, 99];
        let mut bytes = header(&row, 24).unwrap();
        assert!(Policy::parse(&bytes).is_ok());
        assert_eq!(&bytes[4..8], &[2, 2, 110, 255]);
        assert_eq!(&bytes[12..14], &[255, 255]);
        bytes = header(&row, 504).unwrap();
        assert_eq!(&bytes[22..], &480u16.to_le_bytes());
        for (at, bad) in [
            (0, 3),
            (1, 3),
            (2, 4),
            (3, 7),
            (4, 255),
            (5, -2),
            (7, 65536),
            (8, 65536),
            (9, -1),
            (10, 256),
            (11, 255),
        ] {
            let mut fields = row;
            fields[at] = bad;
            assert_eq!(header(&fields, 24), None);
        }
        assert_eq!(header(&row, 505), None);
        assert_eq!(header(&row, 23), None);
    }
}
