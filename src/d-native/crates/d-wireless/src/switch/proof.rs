//! PhoneProjection callbacks have no selection token. The app verifies
//! identity and samples the OEM objects in order. Only the values below
//! cross the boundary, never addresses, device objects or serial numbers.
const GPM: i32 = 1;
const SPP: i32 = 2;

pub(crate) fn probes(kind: i32, status: i32) -> i32 {
    match (kind, status) {
        (2, 2 | 3) => GPM,
        (2, 5) => GPM | SPP,
        (1, 5) => SPP,
        (1 | 2, 0..=4) => 0,
        _ => -1,
    }
}

// An END must never supersede a live holder. For READY a matching
// SPP request and a fresh session report are independent proofs.
pub(crate) fn callback(
    kind: i32,
    status: i32,
    flags: i32,
    row: &[i32],
    mask: i64,
    slot_status: i64,
) -> Option<i64> {
    let [slot_type, record, ready, mode, gpm, spp] = *row.first_chunk::<6>()?;
    let slot = i32::try_from(slot_status).ok()?;
    if row.len() != 6
        || probes(kind, status) < 0
        || !(0..=3).contains(&flags)
        || !(0..=15).contains(&mask)
        || slot < 0
    {
        return Some(0);
    }
    let same = flags & 1 != 0;
    let entry = flags & 2 != 0 && (slot_type != kind || !matches!(slot, 2 | 3) || same);
    let live = kind != 2 || (mode == 2 && gpm > 0);
    let facts = i32::from(same) | (i32::from((mask as i32)&kind!=0)<<1)
        |(i32::from(live)<<2)|(i32::from(ready==1)<<3)
        // SPP is read only for a matching request in the current profile.
        |(if spp==2 {48} else {0})|(i32::from(entry)<<6);
    Some(i64::from(super::corroborated(status, facts, record, slot)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn callbacks_require_their_own_evidence() {
        for kind in 1..=2 {
            for status in -1..=6 {
                let plan = probes(kind, status);
                assert_eq!(plan < 0, !(0..=5).contains(&status));
                if plan >= 0 {
                    assert_eq!(plan & GPM != 0, kind == 2 && matches!(status, 2 | 3 | 5));
                    assert_eq!(plan & SPP != 0, status == 5);
                }
                for mask in 0..=15 {
                    for slot_type in 0..=2 {
                        for slot in 0..=4 {
                            for f in 0..=3 {
                                for record in 0..=4 {
                                    for (mode, gpm, spp, ready) in
                                        [(2, 6, 0, 1), (2, 0, 2, 1), (1, 6, 2, 0), (1, 0, -1, 1)]
                                    {
                                        let held = mask & kind != 0;
                                        let active = kind != 2 || mode == 2 && gpm > 0;
                                        let stored = f & 1 != 0 && matches!(slot, 2 | 3);
                                        let entering = f & 2 != 0
                                            && !(slot_type == kind
                                                && matches!(slot, 2 | 3)
                                                && f & 1 == 0);
                                        let expected = match status {
                                            2 | 3 => {
                                                held && active
                                                    && (entering
                                                        || stored && matches!(record, 2 | 3))
                                            }
                                            5 => {
                                                ready == 1
                                                    && ((held && active && stored) || spp == 2)
                                            }
                                            0 | 1 | 4 => !held,
                                            _ => false,
                                        };
                                        let readings = [slot_type, record, ready, mode, gpm, spp];
                                        assert_eq!(
                                            callback(
                                                kind,
                                                status,
                                                f,
                                                &readings,
                                                mask.into(),
                                                slot.into()
                                            ),
                                            Some(i64::from(expected))
                                        );
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        for mask in [-1, 16, i64::MAX] {
            assert_eq!(callback(2, 4, 0, &[0; 6], mask, 0), Some(0));
        }
        assert_eq!(callback(1, 4, 1, &[0; 5], 0, 0), None);
    }
}
