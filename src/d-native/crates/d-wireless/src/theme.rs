// SPDX-License-Identifier: GPL-3.0-or-later
//! iAP2/DiPO file snapshots. Use the same row parser and the same
//! two-level TLV validator as libDCarPlay. No reply bytes escape the call.
use d_common::iap2_gate::{number, numbers, ReplyMode, MAX_REPLY};

fn decode(op: i32, mode: i32, bytes: &[u8], now: i64) -> Option<i64> {
    match op {
        40 => Some(i64::from(mode == 2 && ReplyMode::Ultra.accepts(bytes))),
        41 => {
            let gate = numbers::<5>(bytes, 7)?;
            Some(i64::from(
                ReplyMode::from_gate(true, gate, now.try_into().ok()?).is_some(),
            ))
        }
        42 => {
            let [1, received, sent, result] = numbers::<4>(bytes, 4)? else {
                return None;
            };
            Some(i64::from(received) | (i64::from(sent) << 16) | (i64::from(result & 7) << 32))
        }
        43 => {
            let [2, offered, accepted, ..] = numbers::<14>(bytes, 7)? else {
                return None;
            };
            Some(i64::from(offered & 15) | (i64::from(accepted & 15) << 4))
        }
        // Android supplies only a bounded prefix of /proc/PID/cmdline.
        // A suffixed process, including DiPO workers, cannot advertise S2.
        870 => Some(i64::from(
            mode == 2 && bytes.starts_with(b"com.daudio.app.dipo\0"),
        )),
        44 => {
            let [pid @ .., b'\n'] = bytes else {
                return None;
            };
            if pid.first() == Some(&b'0') {
                return None;
            }
            Some(i64::from(number(pid, 7)?))
        }
        _ => None,
    }
}

pub(super) fn read(op: i32, size: i32, mode: i32, data: &mut [i32], now: i64) -> i64 {
    let mut bytes = [0u8; MAX_REPLY];
    let len = size as usize;
    let result = if len <= MAX_REPLY && data.len() == len.div_ceil(4) {
        for (chunk, word) in bytes.as_chunks_mut::<4>().0.iter_mut().zip(data.iter()) {
            *chunk = word.to_le_bytes();
        }
        bytes.get(..len).and_then(|row| decode(op, mode, row, now))
    } else {
        None
    };
    d_common::zeroize(&mut bytes);
    for word in data.iter_mut() {
        // SAFETY: the JNI array has already been copied into this private stack buffer.
        unsafe { core::ptr::write_volatile(word, 0) }
    }
    result.unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reports_only_rows_the_sender_will_accept() {
        assert_eq!(decode(41, 0, b"1 1 0 30 1\n", 50), Some(1));
        assert_eq!(decode(41, 0, b"1 1 0 30 1\n", 51), Some(0));
        assert_eq!(decode(41, 0, b"1 1 0 30 1", 50), None);
        assert_eq!(decode(42, 0, b"1 4 3 1\n", 0), Some(0x1_0003_0004));
        assert_eq!(decode(42, 0, b"1 4 3 1 0\n", 0), None);
        assert_eq!(
            decode(43, 0, b"2 7 6 1 1 3 1 1 1 1 1 4 3 1\n", 0),
            Some(0x67)
        );
        assert_eq!(decode(43, 0, b"2 7 7\n", 0), None);
        for bad in [&b"0\n"[..], b"09\n", b"12345678\n", b"9", b"7 \n"] {
            assert_eq!(decode(44, 0, bad, 0), None);
        }
        for name in [
            &b"com.daudio.app.dipo"[..],
            b"com.daudio.app.dipo:service\0",
            b"com.daudio.app.dip\0",
        ] {
            assert_eq!(decode(870, 2, name, 0), Some(0));
        }
        for name in [&b"com.daudio.app.dipo\0"[..], b"com.daudio.app.dipo\0tail"] {
            assert_eq!(decode(870, 2, name, 0), Some(1));
            assert_eq!(decode(870, 0, name, 0), Some(0));
        }
        let mut data = [
            i32::from_le_bytes(*b"1234"),
            i32::from_le_bytes(*b"5\n\0\0"),
        ];
        assert_eq!(read(44, 6, 0, &mut data, 0), 12345);
        assert_eq!(data, [0, 0]);
        assert_eq!(read(40, 513, 2, &mut data, 0), -1);
        assert_eq!(read(40, 6, 2, &mut data, 0), 0);
        assert_eq!(read(40, 8, 2, &mut [], 0), -1);
    }
}
