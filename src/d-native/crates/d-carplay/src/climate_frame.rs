// SPDX-License-Identifier: GPL-3.0-or-later
//! Use the server's DCL1 codec for the CP client too. The worker owns its
//! socket and queue. One local record is committed only after full validation.
mod exchange;
use super::ABI;
use core::{ffi::c_void, mem::MaybeUninit};
use d_climate_wire::{dcc4::REPLY_WORDS, dcl1, CallerRole, Dcl1, BUILD_HASH, HEADER_BYTES};
use d_danpung_cp::version::ALL_CAPS_MASK;
use d_kitkat_rt::jni::{IntArray, JniEnv, JniLocalFrameGuard};

const FIELDS: usize = REPLY_WORDS + 2;
const MAX_RESPONSE: usize = HEADER_BYTES + 12 + 4 * REPLY_WORDS;
const MAX_REQUEST: usize = HEADER_BYTES + 13;

fn request(op: i32, values: &[i32], hash: u64) -> Option<Dcl1> {
    Some(match (u8::try_from(op).ok()?, values) {
        (dcl1::HELLO, []) if hash == BUILD_HASH => Dcl1::Hello {
            role: CallerRole::Cp,
            abi_ver: ABI,
            build_hash: BUILD_HASH,
        },
        (dcl1::SUB, &[mask]) => Dcl1::Sub { mask: mask as u32 },
        (dcl1::PING, &[nonce]) => Dcl1::Ping {
            nonce: nonce as u32,
        },
        (dcl1::PONG, &[nonce]) => Dcl1::Pong {
            nonce: nonce as u32,
        },
        (dcl1::REQ, &[id, op, expected, limit @ 1..=d_climate_wire::MAX_REQUEST_MS]) => Dcl1::Req {
            req_id: id as u32,
            dcc4_op: u8::try_from(op).ok()?,
            expected,
            deadline_ms: limit as u16,
        },
        _ => return None,
    })
}

fn response(bytes: &[u8]) -> Option<(u8, [i32; FIELDS])> {
    let message = Dcl1::decode(bytes).ok()?;
    let (kind, id, code, values) = match message {
        Dcl1::HelloOk {
            epoch,
            caps_mask,
            words,
        } => (
            dcl1::HELLO_OK,
            epoch,
            (caps_mask as u32 & ALL_CAPS_MASK) as i32,
            words,
        ),
        Dcl1::Evt {
            seq,
            caps_mask,
            words,
        } => (
            dcl1::EVT,
            seq,
            (caps_mask as u32 & ALL_CAPS_MASK) as i32,
            words,
        ),
        Dcl1::Rep { req_id, why, words } => (dcl1::REP, req_id, why, words),
        Dcl1::Ping { nonce } => (dcl1::PING, nonce, 0, [0; REPLY_WORDS]),
        Dcl1::Pong { nonce } => (dcl1::PONG, nonce, 0, [0; REPLY_WORDS]),
        _ => return None,
    };
    let mut result = [0; FIELDS];
    let [stamp, aux, words @ ..] = &mut result;
    *stamp = id as i32;
    *aux = code;
    *words = values;
    Some((kind, result))
}

// Operation zero decodes exactly arg bytes (the receive buffer may be larger).
// Other operations encode into a bounded destination. Only HELLO carries a
// Java build tag. Reject a mismatched client before opening the subscription.
pub(super) unsafe extern "system" fn native_climate_frame(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    values: *mut c_void,
    bytes: *mut c_void,
    arg: i64,
) -> i32 {
    // SAFETY: bytes is the current JNI byte[] argument. The guard scopes both arrays.
    let Ok((_frame, packet)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, bytes) }) else {
        return -1;
    };
    // SAFETY: values is the int[] from the same registered call.
    let Ok(fields) = (unsafe { IntArray::open(&env, values) }) else {
        return -1;
    };
    if (256..=259).contains(&op) {
        return exchange::drive(op, &fields, &packet, arg).unwrap_or(-1);
    }
    if op == super::policy::producer::CODE {
        let mut scratch = [MaybeUninit::uninit(); 12];
        let Ok(input) = fields.read_all(&mut scratch) else { return -1 };
        let Some(header) = super::policy::producer::header(input, packet.length()) else {
            return -1;
        };
        return if packet.write(0, &header).is_ok() { 24 } else { -1 };
    }
    if op == 0 {
        let mut scratch = [MaybeUninit::uninit(); MAX_RESPONSE];
        let Ok(n) = usize::try_from(arg) else {
            return -1;
        };
        if n > packet.length() as usize || fields.length() != FIELDS as i32 {
            return -1;
        }
        let Some(slice) = scratch.get_mut(..n) else {
            return -1;
        };
        let Ok(incoming) = packet.read(0, slice) else {
            return -1;
        };
        let Some((kind, words)) = response(incoming) else {
            return -1;
        };
        if fields.write(0, &words).is_err() {
            return -1;
        }
        i32::from(kind)
    } else {
        let mut scratch = [MaybeUninit::uninit(); 4];
        let Ok(input) = fields.read_all(&mut scratch) else {
            return -1;
        };
        let Some(message) = request(op, input, arg as u64) else {
            return -1;
        };
        let mut frame = [0; MAX_REQUEST];
        let Ok(n) = message.encode(&mut frame) else {
            return -1;
        };
        let Some(out) = frame.get(..n) else {
            return -1;
        };
        if packet.length() != n as i32 || packet.write(0, out).is_err() {
            return -1;
        }
        n as i32
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn outbound_cp_build_and_deadline() {
        let mut bytes = [0; MAX_REQUEST];
        let hello = request(1, &[], BUILD_HASH).expect("current build");
        assert_eq!(hello.encode(&mut bytes), Ok(21));
        assert!(super::super::valid_frame(
            d_climate_wire::Protocol::Dcl1,
            &bytes,
            true
        ));
        assert_eq!(request(1, &[], BUILD_HASH ^ 1), None);
        assert_eq!(request(16, &[4, 0, -1, 0], 0), None);
        assert_eq!(request(16, &[4, 0, -1, 601], 0), None);
        assert_eq!(
            request(16, &[4, 0, -1, 600], 0)
                .expect("snapshot")
                .encode(&mut bytes),
            Ok(19)
        );
        assert_eq!(request(16, &[4, 256, -1, 600], 0), None);
        assert_eq!(request(0x110, &[4, 0, -1, 600], 0), None);
        assert_eq!(request(17, &[], 0), None);
    }
    #[test]
    fn incoming_preserves_status_and_full_width_sequence() {
        let mut bytes = [0; MAX_RESPONSE];
        let mut words = [0; REPLY_WORDS];
        words[25] = i32::MIN;
        let n = Dcl1::Evt {
            seq: u32::MAX,
            caps_mask: u64::MAX,
            words,
        }
        .encode(&mut bytes)
        .expect("event");
        let (op, row) = response(&bytes[..n]).expect("decoded event");
        assert_eq!(
            (op, row[0], row[1], row[27]),
            (dcl1::EVT, -1, ALL_CAPS_MASK as i32, i32::MIN)
        );
        for i in 0..n {
            assert!(response(&bytes[..i]).is_none());
        }
        let n = Dcl1::Rep {
            req_id: 0x80000000,
            why: -5,
            words,
        }
        .encode(&mut bytes)
        .expect("reply");
        let (op, row) = response(&bytes[..n]).expect("decoded reply");
        assert_eq!(
            (op, row[0], row[1], row[27]),
            (dcl1::REP, i32::MIN, -5, i32::MIN)
        );
        assert!(response(&bytes).is_none());
        let n = Dcl1::Sub { mask: u32::MAX }
            .encode(&mut bytes)
            .expect("subscribe");
        assert!(response(&bytes[..n]).is_none());
    }
}
