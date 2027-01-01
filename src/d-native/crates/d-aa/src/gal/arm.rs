//! Synchronous use of the current, verified MessageRouter. No pointer from
//! the OEM object graph is ever saved for later use.
use super::{energy, with};
use core::ffi::{c_char, c_void, CStr};
use core::sync::atomic::{AtomicPtr, Ordering};
use d_projection_ipc::local::now_ms;

static QUEUE: AtomicPtr<c_void> = AtomicPtr::new(core::ptr::null_mut());

pub(crate) fn install(address: *const c_void) {
    QUEUE.store(address.cast_mut(), Ordering::Release);
}
unsafe extern "C" {
    fn __system_property_get(key: *const c_char, dst: *mut u8) -> i32;
    fn __system_property_find(key: *const c_char) -> *const c_void;
    fn __system_property_serial(info: *const c_void) -> u32;
}
fn setting(key: &CStr) -> u8 {
    let mut flag = [0u8; 96];
    // SAFETY: Android property buffer (PROP_VALUE_MAX=92 on API 19).
    if unsafe { __system_property_get(key.as_ptr(), flag.as_mut_ptr()) } == 1 {
        flag[0]
    } else {
        0
    }
}
fn on(key: &CStr) -> bool {
    setting(key) == b'1'
}
// Read the generation of this specific property. The same text can be
// observed before and after OFF -> ON inside a single Java polling period.
// API 19 serials have the length in the high byte and bit zero marks a write.
fn generation(key: &CStr, expected: u8) -> u32 {
    // SAFETY: NUL-terminated key, and a system-owned property valid for the process.
    let info = unsafe { __system_property_find(key.as_ptr()) };
    if info.is_null() {
        return 0;
    }
    // SAFETY: serial reads borrow the non-null property without retaining it.
    let serial = unsafe { __system_property_serial(info) };
    if serial >> 24 == 1 && serial & 1 == 0 && setting(key) == expected
        // SAFETY: same property, including while Android updates its value.
        && unsafe { __system_property_serial(info) } == serial
    {
        serial
    } else {
        0
    }
}
pub(crate) fn consent() -> u32 {
    let stamp = generation(c"sys.danpung.aaenergy", b'1');
    if stamp != 0 && on(c"sys.danpung.evm") && on(c"sys.danpung.diag") {
        stamp
    } else {
        0
    }
}
pub(super) fn radio(mode: i32) -> u32 {
    if !matches!(mode, 1 | 2) || !on(c"sys.danpung.diag") {
        return 0;
    }
    generation(c"sys.danpung.aaradio", if mode == 2 { b'2' } else { b'1' })
}

// mode 0: SDP, owner is the original buffer length. 1..255: RX request
// on the active channel. 257..511: TX clock from the same OEM sensor.
// RX returns one only once we have taken responsibility for the answer.
pub(crate) unsafe extern "C" fn sensor(mode: u32, owner: usize, body: *mut u8, len: u32) -> u32 {
    let original = if mode == 0 { len } else { 0 };
    let function = QUEUE.load(Ordering::Acquire);
    if owner == 0 || (mode != 0 && function.is_null()) {
        return original;
    }
    let Some(now) = now_ms() else { return original };
    if mode == 0 {
        if body.is_null() || len < 2 || owner > 65535 || owner < (len as usize) {
            return len;
        }
        // SAFETY: the tx entry supplies the capacity before the two in-place
        // compactions and the actual length afterwards, on this same stack.
        let buf = unsafe { core::slice::from_raw_parts_mut(body, owner) };
        if super::radio::can_offer() {
            if let Some(message) = buf.get_mut(..len as usize) {
                if super::declare_radio(message).is_some() {
                    super::radio::track(0);
                }
            }
        }
        let revision = consent();
        if function.is_null() {
            return len;
        }
        return super::discover(revision, buf, len as usize, now) as u32;
    }
    let channel = mode as u8;
    if channel == 0 || mode > 511 {
        return 0;
    }
    let request = mode < 256;
    let wanted = if request {
        if body.is_null() || !(1..=64).contains(&len) {
            return 0;
        }
        // SAFETY: checked channel 3 endpoint and live bounded IoBuffer.
        let payload = unsafe { core::slice::from_raw_parts(body, len as usize) };
        if let Some(id) = energy::request(payload) {
            Some(id)
        } else if energy::ordinary(payload)
            .is_some_and(|key| with(|l| l.legacy_ready(key)) == Some(true))
        {
            None
        } else {
            return 0;
        }
    } else {
        with(|l| {
            if l.offered != 0 && l.seen & 2 == 0 {
                l.seen |= 2;
                l.dirty = true;
            }
        });
        None
    };
    // SAFETY: pinned MessageRouter::queueOutgoing propagates the int
    // returned by ChannelManager (0 accepted, -5 when no channel exists).
    let queue = unsafe {
        core::mem::transmute::<*mut c_void, unsafe extern "C" fn(usize, u8, *mut u8, u32) -> i32>(
            function,
        )
    };
    super::transmit(
        now,
        wanted,
        |stamp| {
            consent() == stamp
                && now_ms().is_some_and(|at| (0..=1000).contains(&at.saturating_sub(now)))
        },
        |tail| {
            // SAFETY: borrowed open router and initialized bytes, synchronous
            // call matching sendSensorResponse / sendSensorBatch.
            unsafe { queue(owner, channel, tail.as_mut_ptr(), tail.len() as u32) }
        },
    )
}
