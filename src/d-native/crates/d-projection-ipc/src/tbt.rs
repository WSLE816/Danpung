// SPDX-License-Identifier: GPL-3.0-or-later
//! One synchronous transfer per AA/CP main-turn event. The existing Java owner
//! decides when to send or clear. No background retry, worker, buffer or timer.
use core::ffi::c_void;
use d_kitkat_rt::jni::JniEnv;

const LOCAL: i32 = 1;

#[cfg(any(target_os = "android", target_os = "linux"))]
mod client {
    use super::LOCAL;
    use crate::local::{absent, now_ms, Deadline, Fd};
    use core::{
        ffi::CStr,
        sync::atomic::{AtomicI64, Ordering},
    };
    use d_common::{TBT_FRAME_BYTES, TBT_PRIMARY, TBT_READY, TBT_REQUEST};

    const SENT: i32 = 0;
    const UNKNOWN: i32 = -1;
    const SUPERSEDED: i32 = -2;
    const READY_MS: i64 = 25;
    const TOTAL_MS: i64 = 75;
    const BUSY: i64 = -1;
    const _: () = assert!(TBT_FRAME_BYTES == 4 * (1 + 9));

    fn encode(fields: [i32; 9]) -> [[u8; 4]; 10] {
        let mut packet = [[0; 4]; 10];
        packet[0] = TBT_REQUEST;
        for (dst, word) in packet.iter_mut().skip(1).zip(fields) {
            *dst = word.to_le_bytes();
        }
        packet
    }

    struct Sender {
        // Zero means idle. A positive value is an absolute monotonic retry time.
        retry: AtomicI64,
    }

    impl Sender {
        const fn new() -> Self {
            Self {
                retry: AtomicI64::new(0),
            }
        }

        fn exchange(
            &self,
            fields: [i32; 9],
            mut enabled: impl FnMut() -> bool,
            connect: impl FnOnce(Deadline) -> Option<Fd>,
            current: impl FnOnce() -> bool,
        ) -> i32 {
            let Some(start) = now_ms() else { return LOCAL };
            let last = self.retry.load(Ordering::Acquire);
            if last == BUSY
                || last > start
                || self
                    .retry
                    .compare_exchange(last, BUSY, Ordering::AcqRel, Ordering::Acquire)
                    .is_err()
            {
                return LOCAL;
            }
            let status;
            let delay;
            if enabled() {
                status = transfer(start, fields, connect, || current() && enabled(), now_ms);
                delay = if status == UNKNOWN { 5_000 } else { 0 };
            } else {
                status = LOCAL;
                delay = 1_000;
            }
            let retry = if delay > 0 {
                now_ms().unwrap_or(start).saturating_add(delay)
            } else {
                0
            };
            self.retry.store(retry, Ordering::Release);
            status
        }
    }

    fn transfer(
        start: i64,
        fields: [i32; 9],
        connect: impl FnOnce(Deadline) -> Option<Fd>,
        allow_commit: impl FnOnce() -> bool,
        mut clock: impl FnMut() -> Option<i64>,
    ) -> i32 {
        let ready = Deadline(start.saturating_add(READY_MS));
        let total = Deadline(start.saturating_add(TOTAL_MS));
        let Some(fd) = connect(ready) else {
            return LOCAL;
        };
        let mut hello = [0u8; 4];
        if fd.read_exact(&mut hello, ready).is_none() || hello != TBT_READY {
            return LOCAL;
        }
        let packet = encode(fields);
        if !allow_commit() || clock().is_none_or(|now| now >= ready.0 || now < start) {
            return LOCAL;
        }
        // Commit point. Even a short write or lost acknowledgement can mean
        // that an OEM Binder call was issued. Only a definite refusal may fall back.
        let mut reply = [0u8; 1];
        if fd.write_all(packet.as_flattened(), total).is_none()
            || fd.read_exact(&mut reply, total).is_none()
            || clock().is_none_or(|now| now >= total.0 || now < start)
        {
            return UNKNOWN;
        }
        match reply {
            [0] => SENT,
            [1] | [2] => LOCAL,
            // Negative blocks both success and local replay. The next *new*
            // event can use the bridge immediately, unlike an uncertain write.
            [d_common::TBT_SUPERSEDED] => SUPERSEDED,
            _ => UNKNOWN,
        }
    }

    pub(super) fn send(fields: [i32; 9], off: &CStr, current: impl FnOnce() -> bool) -> i32 {
        static CLIENT: Sender = Sender::new();
        CLIENT.exchange(
            fields,
            || {
                // Check these both before dial and again immediately before commit.
                absent(c"/data/nemesis/danpung-control/D.off")
                    && absent(c"/data/nemesis/danpung-control/D.off.safemode")
                    && absent(c"/data/nemesis/danpung-control/DCore.off")
                    && absent(c"/data/nemesis/danpung-control/DClimate.off")
                    && absent(c"/data/nemesis/danpung-control/DTbt.off")
                    && absent(off)
            },
            |until| Fd::connect(TBT_PRIMARY.as_bytes(), until),
            current,
        )
    }

    #[cfg(all(test, target_os = "linux"))]
    mod tests {
        include!("tbt/tests.rs");
    }
}

// Java passes raw float bits in two int slots. This makes the contract independent
// of the floating point calling convention and preserves signed zero and NaN payloads.
macro_rules! entry {
    ($name:ident, $switch:literal) => {
        /// # Safety
        /// Called only by Dalvik from a registered static method on the supplied bridge.
        pub unsafe extern "system" fn $name(
            env: JniEnv,
            class: *mut c_void,
            turn: i32,
            side: i32,
            angle_bits: i32,
            distance_bits: i32,
            a5: i32,
            a6: i32,
            unit: i32,
            bar: i32,
            error: i32,
        ) -> i32 {
            let fields = [
                turn,
                side,
                angle_bits,
                distance_bits,
                a5,
                a6,
                unit,
                bar,
                error,
            ];
            #[cfg(any(target_os = "android", target_os = "linux"))]
            {
                client::send(fields, $switch, || {
                    // SAFETY: send rechecks the same bridge synchronously on the
                    // originating JNI thread, before its local class expires.
                    (unsafe {
                        d_kitkat_rt::jni::static_boolean(env, class, c"canSubmitPrimaryTbt")
                    }) == Ok(true)
                })
            }
            #[cfg(not(any(target_os = "android", target_os = "linux")))]
            {
                let _ = (env, class, fields);
                LOCAL
            }
        }
    };
}

entry!(aa, c"/data/nemesis/danpung-control/DAA.off");
entry!(carplay, c"/data/nemesis/danpung-control/DCarPlay.off");
