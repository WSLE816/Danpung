// SPDX-License-Identifier: GPL-3.0-or-later
//! One JNI call returns one complete wire message. Invalid bounds, unavailable
//! JNI functions or failed Dalvik allocations do not yield a partial packet.

use super::{
    catalog::{Layout, Limits, Pair, SPEC_WORDS},
    discovery::{self, Session, MAX_ENTRY},
    encode::Writer,
    request::{MAX_LISTENERS, MAX_MESSAGE},
    selection,
};
use core::{ffi::c_void, mem::MaybeUninit, ptr};
use d_climate_wire::aa_layout;
use d_kitkat_rt::jni::{ByteArray, IntArray, JniEnv, JniLocalFrameGuard};

const MAX_REPLY: usize = MAX_MESSAGE + MAX_LISTENERS * 20 + 2;

pub(super) fn read_layout(input: &IntArray<'_>) -> Option<Layout> {
    let mut slots = [MaybeUninit::uninit(); SPEC_WORDS];
    let spec = input
        .read(0, slots.get_mut(..input.length() as usize)?)
        .ok()?;
    Layout::new(spec)
}

fn description(
    frame: JniLocalFrameGuard<'_>,
    operation: i32,
    spec: Option<IntArray<'_>>,
    enabled: i32,
    vent: i32,
    steps: i32,
) -> Option<*mut c_void> {
    let mut buffer = [0; MAX_ENTRY];
    let mut writer = Writer::new(&mut buffer);
    if operation == 0 {
        discovery::property(&mut writer, Pair::from_slot(enabled)?)?;
    } else {
        let layout = read_layout(spec.as_ref()?)?;
        discovery::write(
            &mut writer,
            operation,
            &layout,
            Session {
                enabled,
                limits: Limits { vent, steps },
            },
        )?;
    }
    let entry = writer.finish()?;
    frame.return_bytes(entry).ok()
}

pub(crate) unsafe extern "system" fn native_control_description(
    env: JniEnv,
    _: *mut c_void,
    operation: i32,
    spec: *mut c_void,
    enabled: i32,
    vent: i32,
    steps: i32,
) -> *mut c_void {
    let encode = || {
        // SAFETY: property-only discovery has no layout. Other operations
        // provide a layout int[] on this same Java thread.
        let (frame, input) = unsafe {
            let frame = JniLocalFrameGuard::push(env).ok()?;
            let input = if operation == 0 {
                None
            } else {
                Some(IntArray::open(&env, spec).ok()?)
            };
            (frame, input)
        };
        description(frame, operation, input, enabled, vent, steps)
    };
    encode().unwrap_or(ptr::null_mut())
}

fn reply(
    frame: JniLocalFrameGuard<'_>,
    kind: i32,
    input: &ByteArray<'_>,
    indices: &IntArray<'_>,
    statuses: Option<&IntArray<'_>>,
    code: i32,
) -> Option<*mut c_void> {
    let mut data = [MaybeUninit::uninit(); MAX_MESSAGE];
    let packet = input
        .read(0, data.get_mut(..input.length() as usize)?)
        .ok()?;
    let mut buffer = [0; MAX_REPLY];
    let mut w = Writer::new(&mut buffer);
    match kind {
        0x8002 => {
            let mut parsed = [MaybeUninit::uninit(); 6];
            w.set_reply(packet, indices.read(0, &mut parsed).ok()?, code)?;
        }
        0x8004 => {
            let n = usize::try_from(code).ok()?;
            let mut pairs = [MaybeUninit::uninit(); 2 * MAX_LISTENERS];
            let mut values = [MaybeUninit::uninit(); MAX_LISTENERS];
            let status = statuses?;
            let codes = status.read(0, values.get_mut(..n)?).ok()?;
            let offsets = indices.read(0, pairs.get_mut(..n.checked_mul(2)?)?).ok()?;
            w.listen_reply(packet, offsets, codes)?;
        }
        _ => return None,
    }
    frame.return_bytes(w.finish()?).ok()
}

pub(crate) unsafe extern "system" fn native_control_reply(
    env: JniEnv,
    _: *mut c_void,
    kind: i32,
    packet: *mut c_void,
    spans: *mut c_void,
    statuses: *mut c_void,
    code: i32,
) -> *mut c_void {
    let encode = || {
        // SAFETY: nativeControlReply receives a packet byte[], span int[]
        // and, only for LISTEN, a status int[] for this synchronous call.
        let (frame, input, indices, codes) = unsafe {
            let (frame, input) = JniLocalFrameGuard::with_bytes(&env, packet).ok()?;
            let indices = IntArray::open(&env, spans).ok()?;
            let codes = if kind == 0x8004 {
                Some(IntArray::open(&env, statuses).ok()?)
            } else {
                None
            };
            (frame, input, indices, codes)
        };
        reply(frame, kind, &input, &indices, codes.as_ref(), code)
    };
    encode().unwrap_or(ptr::null_mut())
}

#[inline(never)]
fn event<const N: usize>(
    frame: JniLocalFrameGuard<'_>,
    input: &ByteArray,
    start: i32,
    len: usize,
    kind: i32,
    raw: i32,
    status: i32,
) -> Option<*mut c_void> {
    let mut data = [MaybeUninit::uninit(); N];
    let property = input.read(start, data.get_mut(..len)?).ok()?;
    let mut buffer = [0; N];
    let mut writer = Writer::new(&mut buffer);
    writer.event(property, kind, raw, status)?;
    frame.return_bytes(writer.finish()?).ok()
}

pub(crate) unsafe extern "system" fn native_control_event(
    env: JniEnv,
    _: *mut c_void,
    packet: *mut c_void,
    from: i32,
    to: i32,
    kind: i32,
    raw: i32,
    status: i32,
) -> *mut c_void {
    let encode = || {
        // SAFETY: this thread owns the frame for the optional property and result.
        let frame = unsafe { JniLocalFrameGuard::push(env) }.ok()?;
        if packet.is_null() && from == 0 && to == 0 && status == 0 {
            // Encode a single CarPropertyValue without the change-event envelope.
            let mut buffer = [0; 12];
            let mut writer = Writer::new(&mut buffer);
            writer.value(kind, raw)?;
            return frame.return_bytes(writer.finish()?).ok();
        }
        // SAFETY: packet is the caller's optional property byte[].
        let input = unsafe { ByteArray::open(&env, packet) }.ok()?;
        if from < 0 || from > to || to > input.length() || input.length() > MAX_MESSAGE as i32 {
            return None;
        }
        let len = to.wrapping_sub(from) as usize;
        // A normal property is 10..12 bytes. The full buffer is only needed for
        // unusual properties with long, opaque extension fields.
        if len <= 64 {
            event::<96>(frame, &input, from, len, kind, raw, status)
        } else {
            event::<{ MAX_MESSAGE + 32 }>(frame, &input, from, len, kind, raw, status)
        }
    };
    encode().unwrap_or(ptr::null_mut())
}

/// Both SET and LISTEN operate on a packet and a layout, with the
/// command or subscription plan returned in a caller-owned int[].
struct Request<'a> {
    frame: JniLocalFrameGuard<'a>,
    input: ByteArray<'a>,
    layout: Layout,
    output: IntArray<'a>,
}

impl<'a> Request<'a> {
    /// The current JNI invocation must supply byte[], int[], int[] in that order.
    unsafe fn open(
        env: &'a JniEnv,
        packet: *mut c_void,
        spec: *mut c_void,
        output: *mut c_void,
    ) -> Option<Self> {
        // SAFETY: the calling entry points have the same three typed array
        // arguments. Nothing escapes their JNI thread or the argument lifetime.
        let (frame, input, spec, output) = unsafe {
            let (frame, input) = JniLocalFrameGuard::with_bytes(env, packet).ok()?;
            (
                frame,
                input,
                IntArray::open(env, spec).ok()?,
                IntArray::open(env, output).ok()?,
            )
        };
        Some(Self {
            frame,
            input,
            layout: read_layout(&spec)?,
            output,
        })
    }
}

#[inline(never)]
fn subscriptions<const N: usize, const R: usize>(
    frame: JniLocalFrameGuard<'_>,
    input: &ByteArray,
    layout: &Layout,
    output: &IntArray,
) -> Option<*mut c_void> {
    let mut data = [MaybeUninit::uninit(); N];
    let packet = input
        .read(0, data.get_mut(..input.length() as usize)?)
        .ok()?;
    let mut words = [0; selection::WORDS];
    let mut buf = [0; R];
    let mut w = Writer::new(&mut buf);
    let mut n = selection::subscribe(packet, layout, &mut words, &mut w)?;
    if words[0] < 0 {
        output.write(0, words.get(..n)?).ok()?;
        return None;
    }
    // Only the receiver requests the per-slot delivery order after the raw rows.
    let plan_end = selection::WORDS + selection::LISTENER_PLAN;
    if matches!(output.length() as usize, size if size == plan_end || size == plan_end + selection::HISTORY) {
        let current = words.get(..n)?;
        output.write(selection::WORDS as i32, &selection::listeners(current)?).ok()?;
        if output.length() as usize > plan_end {
            let mut history = [MaybeUninit::uninit(); selection::HISTORY];
            let rows = output.read(plan_end as i32, &mut history).ok()?;
            selection::remember(current, packet.len(), rows)?;
            output.write(plan_end as i32, rows).ok()?;
            n = selection::current_trace(&mut words, packet.len())?;
        }
    }
    output.write(0, words.get(..n)?).ok()?;
    frame.return_bytes(w.finish()?).ok()
}

pub(crate) unsafe extern "system" fn native_control_listen(
    env: JniEnv,
    _: *mut c_void,
    packet: *mut c_void,
    spec: *mut c_void,
    output: *mut c_void,
) -> *mut c_void {
    let listen = || {
        // SAFETY: nativeControlListen lends its byte[], int[], int[] arguments.
        let Request {
            frame,
            input,
            layout,
            output: out,
        } = unsafe { Request::open(&env, packet, spec, output) }?;
        if input.length() <= 512 {
            subscriptions::<512, { 512 + 20 * MAX_LISTENERS + 2 }>(frame, &input, &layout, &out)
        } else {
            subscriptions::<MAX_MESSAGE, MAX_REPLY>(frame, &input, &layout, &out)
        }
    };
    listen().unwrap_or(ptr::null_mut())
}

pub(crate) unsafe extern "system" fn native_control_set(
    env: JniEnv,
    _: *mut c_void,
    packet: *mut c_void,
    spec: *mut c_void,
    vent: i32,
    steps: i32,
    output: *mut c_void,
) -> u8 {
    let decode = || {
        // SAFETY: nativeControlSet lends the same argument types as LISTEN.
        let Request {
            frame: _frame,
            input,
            layout,
            output: target,
        } = unsafe { Request::open(&env, packet, spec, output) }?;
        let mut bytes = [MaybeUninit::uninit(); MAX_MESSAGE];
        let raw = input
            .read(0, bytes.get_mut(..input.length() as usize)?)
            .ok()?;
        let result = selection::command(raw, &layout, Limits { vent, steps })?;
        if target.length() == 17 {
            let mut queue = [MaybeUninit::uninit(); 7];
            let slots = target.read(10, &mut queue).ok()?.try_into().ok()?;
            let admission = selection::admit(result, slots)?;
            target.write(10, &admission).ok()?;
        }
        target.write(0, &result).ok()
    };
    u8::from(decode().is_some())
}

// Settings files may contain one final LF or CRLF. The phone parser and
// the editor's direct text API remain strict about trailing bytes.
fn from_file(bytes: &[u8]) -> Option<aa_layout::Spec> {
    let text = bytes.strip_suffix(b"\r\n").or_else(|| bytes.strip_suffix(b"\n")).unwrap_or(bytes);
    aa_layout::Spec::parse_bytes(text)
}

pub(crate) unsafe extern "system" fn native_control_layout(
    env: JniEnv,
    _: *mut c_void,
    input: *mut c_void,
    length_or_id: i32,
) -> *mut c_void {
    let layout = || {
        // SAFETY: preset and custom layouts both return a fresh local array.
        let frame = unsafe { JniLocalFrameGuard::push(env) }.ok()?;
        let spec = if input.is_null() {
            aa_layout::Spec::preset(u8::try_from(length_or_id).ok()?)?
        } else {
            let mut data = [MaybeUninit::uninit(); aa_layout::MAX_BYTES + 2];
            // SAFETY: input is the provided custom-layout byte[].
            let source = unsafe { ByteArray::open(&env, input) }.ok()?;
            if length_or_id == -1 {
                from_file(source.read_all(&mut data).ok()?)?
            } else {
                let raw = source.read(0, data.get_mut(..length_or_id as usize)?).ok()?;
                aa_layout::Spec::parse_bytes(raw)?
            }
        };
        frame.return_words(spec.words()).ok()
    };
    layout().unwrap_or(ptr::null_mut())
}

/// One allocation per declaration. The final slice is in the same order as
/// the PRIMARY group. Left/right are counts of the original editor slots.
pub(super) fn layout_info<'a>(
    spec: &[i32],
    out: &'a mut [i32; 7 + SPEC_WORDS],
) -> Option<&'a [i32]> {
    use super::catalog::Pair::*;
    let (&[_, left, _, flags], slots) = spec.split_first_chunk::<4>()?;
    let (header, shown) = out.split_first_chunk_mut::<7>()?;
    let fp = aa_layout::fingerprint(spec)?;
    if slots.is_empty() && flags & aa_layout::MIGRATED_EMPTY != 0 {
        *header = [fp, 0, 0, 0, 0, 0, 0];
        return out.get(..7);
    }
    let layout = Layout::new(spec)?;
    let mut driver = left;
    let mut seed = 0;
    let controls = layout.controls()?;
    for (&pair, dst) in controls.iter().zip(shown) {
        *dst = pair as i32;
        driver = (driver & !pair.mask()) | if layout.driver(pair) { pair.mask() } else { 0 };
        seed |= match pair {
            RearDefrost | DriverHeat | PassengerHeat | LeftRearHeat | RightRearHeat
            | DriverVent | PassengerVent | SteeringHeat | MaxAc => 1,
            DriverTemp | PassengerTemp | Dual => 2,
            _ => 0,
        };
    }
    let n = slots
        .iter()
        .filter(|&&slot| left & (1 << slot) != 0)
        .count() as i32;
    *header = [
        fp,
        n,
        (slots.len() as i32).checked_sub(n)?,
        layout.declared,
        driver,
        discovery::config_count(&layout),
        seed,
    ];
    out.get(..controls.len().checked_add(7)?)
}

pub(crate) unsafe extern "system" fn native_control_info(
    env: JniEnv,
    _: *mut c_void,
    spec: *mut c_void,
) -> *mut c_void {
    let info = || {
        // SAFETY: JNI provides a local layout int[] and a frame on this thread.
        let (frame, source) = unsafe { JniLocalFrameGuard::with_words(&env, spec) }.ok()?;
        let mut data = [MaybeUninit::uninit(); SPEC_WORDS];
        let spec = source
            .read(0, data.get_mut(..source.length() as usize)?)
            .ok()?;
        let mut out = [0; 7 + SPEC_WORDS];
        frame.return_words(layout_info(spec, &mut out)?).ok()
    };
    info().unwrap_or(ptr::null_mut())
}

#[cfg(test)]
mod file_tests {
    use super::from_file;
    #[test]
    fn exact_file_end_only() {
        for raw in [&b"1"[..],b"1\n",b"1\r\n"] {
            assert_eq!(from_file(raw).unwrap().words()[0], 1);
        }
        for raw in [&b"\n"[..], b"1\n\n",b"1\r",b"1 \n", b"1\0",b"1\r\n\n",b"1\nx"] {
            assert!(from_file(raw).is_none());
        }
    }
}
