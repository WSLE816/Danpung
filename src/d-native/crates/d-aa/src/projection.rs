// SPDX-License-Identifier: GPL-3.0-or-later
//! Receiver-owned transactions. Each Java caller holds its existing
//! monitor and passes a copy of the numeric state. No receiver is retained.
//! Keep the large per-domain dispatch functions out of this ARM entry
//! frame. Combining all their stack slots increases register spills and
//! the size of the receiver DSO even under size-optimized LTO.
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{ByteArray, JniEnv, JniLocalFrameGuard};

pub(super) unsafe extern "system" fn native_projection(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    input: *mut c_void,
    bytes: *mut c_void,
    now: i64,
    aux: i64,
) -> i32 {
    // SAFETY: nativeProjection has an int[] in this position. It is only
    // accessed within the local frame of the calling VM thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_words(&env, input) }) else {
        return -1;
    };
    if op == 26 {
        // SAFETY: nativeProjection's third argument is an optional byte array,
        // borrowed only within the validated local frame above.
        let Ok(dst) = (unsafe { ByteArray::open(&env, bytes) }) else {
            return -1;
        };
        return super::nav_trace::observation(&array, &dst, now, aux).unwrap_or(-1);
    }
    let mut scratch = [MaybeUninit::uninit(); 160];
    // Frequent touch journal events never inspect the display cache.
    let raw = if op == 198 && !(7..=9).contains(&now)
        && array.length() == super::snapshot::WORDS as i32 {
        let Some(prefix) = scratch.get_mut(..super::snapshot::INPUT) else {return -1};
        array.read(0, prefix)
    } else {
        array.read_all(&mut scratch)
    };
    let Ok(words) = raw else { return -1; };
    match op {
        214 if words.is_empty() && aux == 0 => {
            return d_climate_wire::request_budget(now as i32);
        }
        206 => return super::nav_owner::observe(words, now, aux),
        200 => return super::cc_guard::startup(words, now, aux).unwrap_or(-1),
        201..=202 => return super::control::channel::effects(op, words).unwrap_or(-1),
        191 => return super::climate::admission(words, now, aux).unwrap_or(-1),
        192 | 193 => return super::climate::observation(words, op == 192),
        _ => {}
    }
    let body = if bytes.is_null() {
        None
    } else {
        // SAFETY: the optional third argument is a byte[] borrowed for
        // this invocation. The local frame also covers this second array.
        let Ok(body) = (unsafe { ByteArray::open(&env, bytes) }) else {
            return -1;
        };
        Some(body)
    };
    if matches!(op, 85..=89 | 101 | 160 | 186..=190) {
        return super::schedule::plan(op, words, now, aux).unwrap_or(-1);
    }
    if matches!(op, 90..=100 | 102..=111 | 218 | 222 | 231..=232 | 234..=235) {
        return body
            .as_ref()
            .and_then(|dst| super::records::record(op, words, dst))
            .unwrap_or(-1);
    }
    let answer = match op {
        1..=18 | 27..=29 | 50 | 205 | 207..=208 | 161..=166 | 181..=185 => {
            super::guidance::dispatch(op, words, now, aux)
        }
        30..=49 | 51..=53 | 212..=213 => super::panel::dispatch(op, words, now, aux),
        20..=25 => super::nav_session::dispatch(op, words, now, aux),
        0x70..=0x7c => super::envelope::dispatch(op, words, body.as_ref(), now, aux),
        60..=69 => super::turn_history::dispatch(op, words, now, aux),
        80..=84 => super::touch::dispatch(op, words, now, aux),
        125..=135 => super::cc_guard::dispatch(op, words, body.as_ref(), now, aux),
        194..=197 => super::audio::step(op, words, now, aux),
        198..=199 => super::snapshot::dispatch(op, words, now, aux),
        174 => body.as_ref().and_then(|packet| {
            let kind = super::control::header(packet)?;
            super::control::channel::dispatch(
                op,
                words,
                i64::from(packet.length()),
                i64::from(kind),
            )
        }),
        203 if now == 1 => return body.as_ref().and_then(super::control::header).unwrap_or(0),
        203 => body
            .as_ref()
            .and_then(|packet| super::control::incoming(words, packet)),
        204 => super::control::pending(words, now, aux),
        170..=178 => super::control::channel::dispatch(op, words, now, aux),
        136..=151 | 167..=169 | 179..=180 | 211 => {
            super::control::receipts::dispatch(op, words, now, aux)
        }
        233 => super::schedule::worker::update(words,now,aux),
        209 => super::route_queue::advance(words,now,aux),
        224..=229 => super::gal::radio::bridge(op,words,body.as_ref(),now,aux),
        219..=221 | 223 => super::gal::bridge(op,words,now,aux),
        215..=217 | 230 => super::media::bridge(op,words,now,aux),
        210 => super::control::notice::step(words,now,aux),
        152..=159 => super::route_queue::dispatch(op, words, now, aux),
        _ => None,
    };
    let Some(result) = answer else { return -1 };
    if !matches!(op,197 | 1..=9 | 11..=13 | 15..=18 | 27..=29 | 152..=159 | 161..=165 | 167..=169 | 179..=185)
        && array.write(0, words).is_err()
    {
        return -1;
    }
    result
}
