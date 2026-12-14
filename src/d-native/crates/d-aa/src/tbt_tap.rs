// SPDX-License-Identifier: GPL-3.0-or-later
//! Drop-only diagnostics. No raw protobuf, text, location, route identity or timestamp on the wire.
use crate::nav_shadow;

#[cfg(any(target_os = "android", test))]
fn sample(kind: i32, body: &[u8]) -> [u8; d_common::TBT_SAMPLE_BYTES] {
    const _: () = assert!(d_common::TBT_SAMPLE_BYTES == 8 + 96);
    let mut packet = [0; d_common::TBT_SAMPLE_BYTES];
    let Some((header, payload)) = packet.split_last_chunk_mut::<96>() else {
        return packet;
    };
    let [tag, size] = header.as_chunks_mut::<4>().0 else {
        return packet;
    };
    *size = (body.len() as u32).to_le_bytes();
    match nav_shadow::parse(kind, body) {
        Some(parsed) => {
            *tag = *b"DTN1";
            *payload = parsed.encode(kind);
        }
        None => *tag = *b"DTN0",
    }
    packet
}

pub(crate) fn publish(kind: i32, body: &[u8]) {
    #[cfg(target_os = "android")]
    crate::climate::unix::observe_tbt(|| sample(kind, body));
    #[cfg(not(target_os = "android"))]
    let _ = (kind, body);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn summary_is_bounded_and_rejection_has_no_input_bytes() {
        let bad = sample(0x8006, &[0xff; 64]);
        assert!(bad.starts_with(b"DTN0"));
        assert!(bad.iter().skip(8).all(|b| *b == 0));
        let ok = sample(0x8006, &[]);
        assert!(ok.starts_with(b"DTN1"));
        assert_eq!(ok.len(), 104);
    }

    #[test]
    fn primary_distance_preserves_the_exact_observer_envelope() {
        let data = [10, 6, 10, 4, 8, 89, 24, 1];
        let packet = sample(0x8007, &data);
        let expected = [0x8007i32, -1, -1, -1, -1, -1, 89, 1];
        let bytes = (*b"DTN1")
            .into_iter()
            .chain(8u32.to_le_bytes())
            .chain(expected.into_iter().flat_map(i32::to_le_bytes))
            .chain([0u8; 64]);
        assert!(packet.into_iter().eq(bytes));
    }
}
