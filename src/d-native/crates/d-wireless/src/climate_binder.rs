// SPDX-License-Identifier: GPL-3.0-or-later
//! Dedicated endpoint in the standalone Binder process. It cannot dispatch
//! arbitrary wireless operations, invoke Java or acquire Android services.
//! The DCore and the Binder both use the same 46-method wire definitions.
use core::ffi::c_void;
use core::mem::MaybeUninit;
use d_climate_wire::{
    dcb1, dcc4, permissions, CallerRole, Dcb1, ListenerEventKind, MethodId, Protocol, BUILD_HASH,
    MAX_ARGS,
};
use d_kitkat_rt::jni::{ByteArray, IntArray, JniEnv};

const HEADER: usize = 8;
const CALL: usize = 50;

// Emit one frozen JVM binding from the same table used by DCore CALL.
// Only public OEM names and descriptors cross the bridge, never JNI refs.
fn binding(code: i32, bytes: &mut [u8]) -> Option<i64> {
    let method = *MethodId::ALL.get(usize::try_from(code).ok()?)?;
    let (name, sig) = method.oem_binding();
    let size = name.len().checked_add(sig.len())?;
    for (dst, b) in bytes
        .get_mut(..size)?
        .iter_mut()
        .zip(name.bytes().chain(sig.bytes()))
    {
        *dst = b;
    }
    Some((method as i64) << 16 | (name.len() as i64) << 8 | sig.len() as i64)
}

// Ordered transaction declarations from the Gen5W DATC and BCM listeners.
// All methods must additionally be void instance callbacks in the live VM.
fn listener_contract(service: i32) -> Option<(i64, i32, &'static [u8; 32])> {
    match service {
        1 => Some((7, 270, b"\x8a\x83\x48\x14\x77\x53\x81\xcc\x8a\x77\x64\x6c\x06\x71\x0f\x84\x83\xa5\xb4\xb0\xbb\x30\x9d\x49\xbc\x2c\x74\x27\x19\x78\x1d\x0c")),
        2 => Some((55, 1822, b"\xb5\xa7\x6b\x60\x55\x0e\xed\x8c\x57\x60\x03\xbe\x00\x18\xd2\xcc\x00\xcd\x89\x3b\x1d\x71\xd5\x87\x2d\x4e\x53\xa9\x66\xf4\xb8\x61")),
        _ => None,
    }
}

// Keep the one-shot declaration buffer off the hot callback stack.
#[inline(never)]
fn verified(input: &ByteArray<'_>, expected: &[u8; 32]) -> Option<i64> {
    let mut buf = [MaybeUninit::uninit(); 1822];
    Some(i64::from(d_common::sha256(input.read_all(&mut buf).ok()?) == *expected))
}

fn listener(code: i32, events: &[i32], service: i64) -> Option<i64> {
    match service {
        1 if (1..=7).contains(&code) => {
            let [temperature, status] = events else { return None };
            Some(if *temperature == code {
                0x101
            } else if *status == code {
                0x103
            } else {
                0
            })
        }
        2 if matches!(code, 0x25 | 0x27) => Some(1),
        2 if (1..=55).contains(&code) && events.len() == 7 => Some(
            events
                .iter()
                .position(|&v| v == code)
                .map_or(0, |i| 0x201i64.wrapping_add(i as i64)),
        ),
        _ => None,
    }
}

// The package and activity may take time to resolve. These are new OEM
// safety readings after that work, not the DEV1 snapshot from startup.
fn ev_dispatch(code: i32, row: &[i32], started: i64, now: i64) -> Option<i64> {
    use d_climate_wire::{ev_parked, EV_BLOCKED, EV_NEAREST, EV_ROUTE, MAX_REQUEST_MS};
    let result = match code {
        1 => EV_NEAREST,
        2 => 1,
        3 => 0,
        4 => EV_ROUTE,
        _ => return None,
    };
    let fresh = started >= 0 && (0..=i64::from(MAX_REQUEST_MS)).contains(&now.saturating_sub(started));
    Some(i64::from(if fresh && ev_parked(row) { result } else { EV_BLOCKED }))
}

fn callback_words(kind: i32, available: i64) -> Option<i64> {
    let event = ListenerEventKind::try_from(u16::try_from(kind).ok()?).ok()?;
    let n = i64::from(event.valc());
    (available >= n.checked_mul(4)?).then_some(n)
}

fn parse(packet: &[u8], out: &mut [i32]) -> Option<i64> {
    let Dcb1::Call {
        call_id,
        caller_role,
        method,
        argc,
        args,
        ..
    } = Dcb1::decode(packet).ok()?
    else {
        return None;
    };
    let [id, role, index, n, words @ ..] = out else {
        return None;
    };
    let slots = <&mut [i32; MAX_ARGS]>::try_from(words).ok()?;
    *id = call_id as i32;
    *role = caller_role as i32;
    *index = method.abi_bit() as i32;
    *n = i32::from(argc);
    *slots = args;
    Some(method as i64)
}

fn response(op: i32, code: i32, values: &[i32], x: i64, y: i64) -> Option<Dcb1> {
    if op == 3 && values.is_empty() {
        return Some(Dcb1::Hello {
            abi_ok_mask: x as u64,
            service_caps: y as u64,
        });
    }
    let mut vals = [0; MAX_ARGS];
    for (slot, word) in vals.get_mut(..values.len())?.iter_mut().zip(values) {
        *slot = *word;
    }
    match op {
        4 if matches!((code, values.len()), (0, 1) | (1, 1) | (3, 3)) => Some(Dcb1::Ret {
            call_id: x as u32,
            status: y as i32,
            valc: code as u8,
            vals,
        }),
        5 => {
            let kind = ListenerEventKind::try_from(u16::try_from(code).ok()?).ok()?;
            if usize::from(kind.valc()) != values.len() {
                return None;
            }
            Some(Dcb1::Lsn {
                svc: kind.service(),
                kind,
                valc: kind.valc(),
                vals,
            })
        }
        _ => None,
    }
}

fn mask(id: i32, args: &[i32]) -> Option<i64> {
    let method = MethodId::try_from(u16::try_from(id).ok()?).ok()?;
    Some(permissions(method, args) as i64)
}

// There is no remembered grant. Stage 7 asks the adapter for role-specific
// facts. Only the final stage (8) can return permission for one transaction.
fn gate(op: i32, role: i32, s: &[i32], ops: i64) -> Option<i64> {
    let &[rear, reverse, mode, sco, enabled, foreground, gear, speed, regulation, kr, last_rear, last_reverse] =
        s
    else {
        return None;
    };
    if ops <= 0 || ops as u64 & !dcc4::MOVING_OPS != 0 || (rear, reverse, mode, sco) != (0, 0, 0, 0)
    {
        return Some(0);
    }
    let role = CallerRole::try_from(u8::try_from(role).ok()?).ok()?;
    if op == 7 {
        return Some(match role {
            CallerRole::Aa => 2,
            CallerRole::Cp => 3,
        });
    }
    if op != 8 || last_rear != 0 || last_reverse != 0 {
        return Some(0);
    }
    Some(i64::from(match role {
        CallerRole::Cp => true,
        CallerRole::Aa => {
            enabled == 1
                && foreground == 1
                && matches!(gear, 0 | 1)
                && (0..511).contains(&speed)
                && matches!(regulation, 0 | 1)
                && ((gear, speed, regulation) == (1, 0, 0) || kr == 1)
        }
    }))
}

// One bootstrap budget per BCM listener. Late polling consumes earlier
// deadlines but must never queue a burst of registrations. A valid pair
// closes the budget even if a later callback has an unknown value.
fn heating_attempt(attempt: i32, current: &[i32], elapsed: i64) -> Option<i64> {
    const RETRY: [i32; 6] = [2000, 5000, 12000, 25000, 60000, 120000];
    if !matches!(current, [] | [_, _]) || matches!(current, [0..=2, 0..=1]) {
        return None;
    }
    let mut next = usize::try_from(attempt).ok()?;
    for &deadline in RETRY.get(next..)? {
        if elapsed < i64::from(deadline) {
            break;
        }
        next = next.checked_add(1)?;
    }
    Some(next as i64)
}

fn fill_heating(current: &[i32], wheel: i32, rear: i32) -> Option<[i32; 2]> {
    let &[old_wheel, old_rear] = current else {
        return None;
    };
    let fill = |old: i32, sample: i32, max: u32| {
        if (old as u32) > max && (sample as u32) <= max {
            sample
        } else {
            old
        }
    };
    let pair = [fill(old_wheel, wheel, 2), fill(old_rear, rear, 1)];
    (pair[0] != old_wheel || pair[1] != old_rear).then_some(pair)
}

// A single writer owns this state. Android only polls a queue, reads
// elapsedRealtime and invokes the services identified by the returned bits.
const GAP_MS: i64 = 40;
const RENEW_MS: i64 = 1_000;
d_kitkat_rt::record!(Schedule {
    served: i32,
    heating: bool,
    checked: i64,
    sent: i64,
    last: i64,
});

fn schedule(phase: i32, words: &mut [i32], now: i64, hint: i64) -> Option<i64> {
    use d_kitkat_rt::words::Record;
    if now < 0 || words.len() != 8 {
        return None;
    }
    let mut s = Schedule::get(&mut words.iter())?;
    if phase != 0
        && (now < s.last
            || s.checked < 0
            || s.checked > now
            || s.sent < -1
            || s.sent > now
            || s.served < 0)
    {
        return None;
    }
    let result = match phase {
        0 => {
            s = Schedule {
                checked: now,
                sent: -1,
                ..Schedule::default()
            };
            0
        }
        // Ask whether callbacks may be drained, then poll after an empty
        // or nonempty drain. A CALL can wake the poll even inside the gap.
        1..=3 if (0..=i64::from(i32::MAX)).contains(&hint) => {
            if phase == 3 {
                s.sent = now;
            }
            let idle = if hint == 0 { 100 } else { hint };
            let gap = if s.sent < 0 {
                0
            } else {
                GAP_MS.saturating_sub(now.saturating_sub(s.sent)).max(0)
            };
            let until_check = RENEW_MS
                .saturating_sub(now.saturating_sub(s.checked))
                .max(1);
            if phase == 1 && gap == 0 {
                0
            } else {
                let delay = if gap != 0 { idle.min(gap) } else { idle };
                delay.min(until_check)
            }
        }
        // A service change invalidates the child's HELLO. Coincident CALLs
        // never consume the heating probe: only the next empty poll may do so.
        4..=6 => {
            let first = phase == 6 && s.served == 0;
            s.served = s.served.saturating_add(i32::from(phase == 6));
            let check = now.saturating_sub(s.checked) >= RENEW_MS;
            if check {
                s.checked = now;
                s.heating = true;
            }
            let heat = phase == 4 && s.heating;
            i64::from(first) | (i64::from(check) << 1) | (i64::from(heat) << 2)
        }
        // Listener attachment and the service probe are Binder calls. Only
        // consume the refresh after the bridge sees the queue still empty.
        7 => i64::from(core::mem::take(&mut s.heating)),
        _ => return None,
    };
    s.last = now;
    s.put(&mut words.iter_mut())?;
    Some(result)
}

// A null, truncated or oversized array never produces a positive grant.
pub(super) unsafe extern "system" fn exchange(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    code: i32,
    values: *mut c_void,
    packet: *mut c_void,
    x: i64,
    y: i64,
) -> i64 {
    let transact = || -> Option<i64> {
        if op == 0 {
            return Some(BUILD_HASH as i64);
        }
        let data = || {
            // SAFETY: exact registered byte[] argument in this live call.
            unsafe { ByteArray::open(&env, packet) }.ok()
        };
        let ints = || {
            // SAFETY: exact registered int[] argument in this live call.
            unsafe { IntArray::open(&env, values) }.ok()
        };
        if op == 19 {
            let (count, length, expected) = listener_contract(code)?;
            if packet.is_null() { return Some(count); }
            let input = data()?;
            if input.length() != length { return Some(0); }
            return verified(&input, expected);
        }
        if op == 16 {
            let array = ints()?;
            let mut data = [core::mem::MaybeUninit::uninit(); 8];
            let mut words = *array.read_all(&mut data).ok()?.first_chunk::<8>()?;
            let plan = schedule(code, &mut words, x, y)?;
            array.write(0, &words).ok()?;
            return Some(plan);
        }
        if op == 1 {
            let mut head = [MaybeUninit::uninit(); HEADER];
            let h = Protocol::Dcb1
                .decode_header(data()?.read(0, &mut head).ok()?)
                .ok()?;
            return Some(i64::from(
                h.op == dcb1::CALL && usize::from(h.len) == CALL - HEADER,
            ));
        }
        if op == 2 {
            let out = ints()?;
            if code != CALL as i32 || out.length() != 12 {
                return None;
            }
            let mut frame = [MaybeUninit::uninit(); CALL];
            let mut row = [0; 12];
            let result = parse(data()?.read(0, &mut frame).ok()?, &mut row)?;
            out.write(0, &row).ok()?;
            return Some(result);
        }
        let mut scratch = [MaybeUninit::uninit(); 12];
        let row = if values.is_null() {
            &[][..]
        } else {
            ints()?.read_all(&mut scratch).ok()?
        };
        match op {
            3..=5 => {
                let mut buf = [0; CALL];
                let n = response(op, code, row, x, y)?.encode(&mut buf).ok()?;
                let out = data()?;
                if out.length() != n as i32 {
                    return None;
                }
                out.write(0, buf.get(..n)?).ok()?;
                Some(n as i64)
            }
            11 if code == -1 && row.is_empty() => Some(MethodId::ALL.len() as i64),
            11 if row.is_empty() => {
                let mut buffer = [0u8; 80];
                let key = binding(code, &mut buffer)?;
                let out = data()?;
                if out.length() != buffer.len() as i32 {
                    return None;
                }
                out.write(0, &buffer).ok()?;
                Some(key)
            }
            12 => Some(i64::from(
                MethodId::try_from(u16::try_from(code).ok()?)
                    .ok()?
                    .abi_bit(),
            )),
            13 => listener(code, row, x),
            18 => ev_dispatch(code, row, x, y),
            14 => callback_words(code, x),
            15 if (0..=1_048_576).contains(&code) => Some(i64::from(code)),
            17 if (1..=2).contains(&code) => Some(100),
            6 => mask(code, row),
            7 | 8 => gate(op, code, row, x),
            9 => heating_attempt(code, row, x),
            10 => {
                let pair = fill_heating(row, i32::try_from(x).ok()?, i32::try_from(y).ok()?)?;
                ints()?.write(0, &pair).ok()?;
                Some(1)
            }
            _ => None,
        }
    };
    transact().unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ev_confirmation_must_still_be_parked_after_resolution() {
        let state = [1, 0, 0, 0, 0];
        for (id, proof) in [(1, 0x4556_5231), (2, 1), (3, 0), (4, 0x4556_5234)] {
            for age in [-1, 0, 1, 600, 601, i64::MAX - 10] {
                let expected = if (0..=600).contains(&age) { proof } else { 0x4556_4231 };
                assert_eq!(ev_dispatch(id, &state, 10, 10 + age), Some(expected));
            }
            for i in 0..5 {
                for value in [-1, 0, 1, 2, i32::MAX] {
                    let mut late = state;
                    late[i] = value;
                    assert_eq!(ev_dispatch(id,&late,10,10),Some(if late == state {proof} else {0x4556_4231}));
                }
                assert_eq!(ev_dispatch(id,&state[..i],10,10),Some(0x4556_4231));
            }
        }
        assert_eq!(ev_dispatch(0, &state, 10, 10), None);
        assert_eq!(ev_dispatch(5, &state, 10, 10), None);
    }
    #[test]
    fn callback_gap_never_defers_a_call_or_loses_a_due_probe() {
        let mut w = [0; 8];
        let t = i64::MAX - 2000;
        assert_eq!(schedule(0, &mut w, t, 0), Some(0));
        assert_eq!(schedule(1, &mut w, t, 0), Some(0));
        assert_eq!(schedule(2, &mut w, t, 0), Some(100));
        assert_eq!(schedule(2, &mut w, t, 3600000), Some(1000));
        assert_eq!(schedule(3, &mut w, t + 7, 100), Some(40));
        assert_eq!(schedule(6, &mut w, t + 9, 0), Some(1));
        assert_eq!(w[0], 1);
        assert_eq!(schedule(1, &mut w, t + 46, 0), Some(1));
        assert_eq!(schedule(1, &mut w, t + 47, 0), Some(0));
        assert_eq!(schedule(2, &mut w, t + 999, 0), Some(1));
        assert_eq!(schedule(6, &mut w, t + 1000, 0), Some(2));
        assert_eq!(schedule(5, &mut w, t + 1040, 0), Some(0));
        assert_eq!(schedule(4, &mut w, t + 1041, 0), Some(4));
        // A CALL arrived during the service lookup. No acknowledgement
        // yet, so the pending refresh survives until a genuinely idle poll.
        assert_eq!(schedule(6, &mut w, t + 1041, 0), Some(0));
        assert_eq!(schedule(4, &mut w, t + 1042, 0), Some(4));
        assert_eq!(schedule(7, &mut w, t + 1042, 0), Some(1));
        assert_eq!(schedule(7, &mut w, t + 1042, 0), Some(0));
        assert_eq!(schedule(4, &mut w, t + 1042, 0), Some(0));
        assert_eq!(schedule(4, &mut w, t + 2000, 0), Some(6));
        let before = w;
        assert_eq!(schedule(1, &mut w, t, 0), None);
        assert_eq!(schedule(1, &mut w[..7], t, 0), None);
        assert_eq!(w, before);
    }

    #[test]
    fn catalog_is_dense_and_listener_events_only_accept_complete_payloads() {
        for (i, &method) in MethodId::ALL.iter().enumerate() {
            let mut dst = [0; 80];
            let key = binding(i as i32, &mut dst).unwrap();
            let (name, sig) = method.oem_binding();
            assert_eq!(key >> 16, method as i64);
            assert_eq!(method.abi_bit(), i as u32);
            let split = ((key >> 8) & 255) as usize;
            let n = split + (key & 255) as usize;
            assert_eq!(&dst[..split], name.as_bytes());
            assert_eq!(&dst[split..n], sig.as_bytes());
            assert_eq!(binding(i as i32, &mut dst[..n - 1]), None);
        }
        assert_eq!(binding(46, &mut [0; 80]), None);
        let datc = [1, 3];
        let bcm = [5, 12, 18, 28, 32, 45, 55];
        for code in -1..=56 {
            let a = listener(code, &datc, 1);
            let b = listener(code, &bcm, 2);
            assert_eq!(a.is_some(), (1..=7).contains(&code));
            assert_eq!(b.is_some(), (1..=55).contains(&code));
            assert_eq!(b == Some(1), matches!(code, 0x25 | 0x27));
        }
        assert_eq!(listener(1, &datc, 1), Some(0x101));
        assert_eq!(listener(3, &datc, 1), Some(0x103));
        for (i, &code) in bcm.iter().enumerate() {
            assert_eq!(listener(code, &bcm, 2), Some(0x201 + i as i64));
        }
        for (kind, n) in [
            (0x101, 8),
            (0x102, 4),
            (0x103, 1),
            (0x104, 1),
            (0x105, 6),
            (0x201, 2),
            (0x202, 4),
            (0x203, 4),
            (0x204, 1),
            (0x205, 1),
            (0x206, 1),
            (0x207, 1),
        ] {
            assert_eq!(callback_words(kind, n * 4 - 1), None);
            assert_eq!(callback_words(kind, n * 4), Some(n));
        }
        assert_eq!(listener(2, &bcm, 1), None);
        assert_eq!(listener(5, &datc, 2), None);
        assert_eq!(callback_words(0x208, 32), None);
    }

    #[test]
    fn heating_admission_and_per_field_fill() {
        for (n, ms) in [2000, 5000, 12000, 25000, 60000, 120000].iter().enumerate() {
            let n = n as i32;
            for missing in [&[][..], &[-1, -1], &[0, 2], &[3, 1]] {
                assert_eq!(heating_attempt(n, missing, ms - 1), Some(i64::from(n)));
                assert_eq!(heating_attempt(n, missing, *ms), Some(i64::from(n) + 1));
                assert_eq!(heating_attempt(n + 1, missing, *ms), Some(i64::from(n) + 1));
            }
        }
        assert_eq!(heating_attempt(0, &[], i64::MAX), Some(6));
        assert_eq!(heating_attempt(0, &[], i64::MIN), Some(0));
        assert_eq!(heating_attempt(4, &[0, 0], 24999), None);
        assert_eq!(heating_attempt(3, &[1], 200000), None);
        for invalid in [-1, 7, i32::MAX] {
            assert_eq!(heating_attempt(invalid, &[], i64::MAX), None);
        }
        let cases = [i32::MIN, -1, 0, 1, 2, 3, 255, i32::MAX];
        for w in cases {
            for r in cases {
                let current = [w, r];
                for a in cases {
                    for b in cases {
                        let mut expected = current;
                        if !(0..=2).contains(&w) && (0..=2).contains(&a) {
                            expected[0] = a;
                        }
                        if !(0..=1).contains(&r) && (0..=1).contains(&b) {
                            expected[1] = b;
                        }
                        assert_eq!(
                            fill_heating(&current, a, b),
                            (expected != current).then_some(expected)
                        );
                    }
                }
            }
        }
    }
    #[test]
    fn calls_use_the_wire_order_and_both_roles() {
        for (index, &method) in MethodId::ALL.iter().enumerate() {
            for caller_role in [CallerRole::Aa, CallerRole::Cp] {
                let call = Dcb1::Call {
                    call_id: 0x80000123,
                    caller_role,
                    svc: method.service(),
                    method,
                    is_write: method.is_write(),
                    argc: method.argc(),
                    args: [-1; MAX_ARGS],
                };
                let mut wire = [0; CALL];
                let mut row = [0; 12];
                assert_eq!(call.encode(&mut wire), Ok(CALL));
                assert_eq!(parse(&wire, &mut row), Some(method as i64));
                assert_eq!(
                    &row[..4],
                    &[
                        0x80000123u32 as i32,
                        caller_role as i32,
                        index as i32,
                        i32::from(method.argc())
                    ]
                );
                for i in 0..CALL {
                    assert_eq!(parse(&wire[..i], &mut row), None);
                }
                for i in [0, 4, 5, 6, 12, 13, 16, 17] {
                    let mut bad = wire;
                    bad[i] = 255;
                    assert_eq!(parse(&bad, &mut row), None);
                }
            }
        }
    }
    #[test]
    fn a_veto_before_or_after_the_audio_query_blocks_each_role() {
        let clean = [0, 0, 0, 0, 1, 1, 1, 0, 0, 0, 0, 0];
        for role in [1, 2] {
            assert_eq!(gate(7, role, &clean, 1 << 32), Some(role as i64 + 1));
            assert_eq!(gate(8, role, &clean, 1 << 32), Some(1));
            for i in [0, 1, 2, 3, 10, 11] {
                for value in [-1, 1] {
                    let mut bad = clean;
                    bad[i] = value;
                    assert_eq!(gate(8, role, &bad, 1 << 32), Some(0));
                }
            }
            for bad in [-1, 0, 1, 1 << 33] {
                assert_eq!(gate(8, role, &clean, bad), Some(0));
            }
        }
        for g in -1..=2 {
            for v in [-1, 0, 1, 510, 511] {
                for r in -1..=2 {
                    for kr in 0..=1 {
                        let expected = matches!(g, 0 | 1)
                            && matches!(r, 0 | 1)
                            && (0..=510).contains(&v)
                            && (kr == 1 || g == 1 && v == 0 && r == 0);
                        assert_eq!(
                            gate(8, 1, &[0, 0, 0, 0, 1, 1, g, v, r, kr, 0, 0], 2),
                            Some(i64::from(expected))
                        );
                    }
                }
            }
        }
        assert_eq!(mask(0x0802, &[1]), Some(1 << 32));
        assert_eq!(mask(0x0104, &[999, 1, 0]), Some(0));
        assert_eq!(mask(0x0802, &[]), Some(0));
        assert_eq!(mask(0x10802, &[1]), None);
        assert!(response(5, 0x0201, &[1], 0, 0).is_none());
    }
}
