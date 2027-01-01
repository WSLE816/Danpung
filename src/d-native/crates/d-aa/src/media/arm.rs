// SPDX-License-Identifier: GPL-3.0-or-later
//! ARM callbacks use only the sampled fields of the four matched OEM calls.
use super::{voice, State, AAC, ACTIVE, CELL, PCM};
use core::{
    ffi::c_void,
    sync::atomic::{AtomicPtr, Ordering},
};
use d_projection_ipc::local::now_ms;

static REVISION: core::sync::atomic::AtomicU32 = core::sync::atomic::AtomicU32::new(0);

pub(super) fn interrupt() {
    REVISION.fetch_add(1, Ordering::AcqRel);
}

static LATENCY: AtomicPtr<c_void> = AtomicPtr::new(core::ptr::null_mut());

static DEPTH: AtomicPtr<c_void> = AtomicPtr::new(core::ptr::null_mut());
static WRITE: AtomicPtr<c_void> = AtomicPtr::new(core::ptr::null_mut());

static SLEEP: AtomicPtr<c_void> = AtomicPtr::new(core::ptr::null_mut());

pub(crate) fn install(
    symbol: *const c_void,
    depth: *const c_void,
    write: *const c_void,
    sleep: *const c_void,
) {
    SLEEP.store(sleep.cast_mut(), Ordering::Release);
    LATENCY.store(symbol.cast_mut(), Ordering::Release);
    DEPTH.store(depth.cast_mut(), Ordering::Release);
    WRITE.store(write.cast_mut(), Ordering::Release);
}

pub(crate) unsafe extern "C" fn packet(service: u32, kind: u32, data: *const u8, len: u32) {
    if service == 0 && kind == 0 {
        crate::gal::reset(len >= 0x501);
        interrupt();
        ACTIVE.reset();
        CELL.epoch.fetch_add(1, Ordering::AcqRel);
        CELL.with(true, |state| {
            state.high = len >= 0x501;
            state.so = !LATENCY.load(Ordering::Acquire).is_null();
        });
        return;
    }
    let id = service as u8;
    if matches!(id, 5 | 21) {
        // STOP can be received before a short beep reaches the audio
        // worker. Keep its adapter armed while the worker drains. Only a
        // new setup or link may disarm it. No other stream is eligible.
        if matches!(kind, 0x8000 | 0x8001) {
            ACTIVE.voice(u32::from(id), kind == 0x8001);
        }
        return;
    }
    if id == 9 && service & 0x100 != 0 && matches!(kind, 0x8008 | 0x8009) {
        let body = if data.is_null() || len > 262144 {
            &[][..]
        } else {
            // SAFETY: same checked IoBuffer as media controls. Never keep its address.
            unsafe { core::slice::from_raw_parts(data, len as usize) }
        };
        crate::gal::navigation(
            kind,
            body,
            if kind == 0x8008 {
                crate::gal::arm::consent()
            } else {
                0
            },
        );
        return;
    }
    if !matches!(id, 1 | 4 | 20) || !matches!(kind, 0x8000..=0x8002 | 0x8014 | 0x8015) {
        return;
    }
    let buf = if len == 0 || len > 768 || data.is_null() {
        &[][..]
    } else {
        // SAFETY: route_tap uses the OEM IoBuffer's checked remaining byte
        // range synchronously. Nothing from it outlives this invocation.
        unsafe { core::slice::from_raw_parts(data, len as usize) }
    };
    let now = now_ms().unwrap_or(-1);
    CELL.with(true, |state| {
        state.high = service & 0x100 != 0;
        state.so = !LATENCY.load(Ordering::Acquire).is_null();
        state.event(id, kind as u16, buf, now);
        ACTIVE.store(state.active(now), Ordering::Release);
    });
}

// The sample is valid only inside the original write call. Never retain a
// track, a buffer, or a C++ object for access by a different thread.
unsafe fn latency(track: usize) -> i32 {
    let function = LATENCY.load(Ordering::Acquire);
    if function.is_null() {
        return -1;
    }
    // SAFETY: The already-loaded, pinned libmedia.so supplies exactly
    // android::AudioTrack::latency_ex(). The receiver passes the live this
    // of AudioTrack::write here, before tail-calling the original method.
    unsafe {
        core::mem::transmute::<*mut c_void, unsafe extern "C" fn(usize) -> i32>(function)(track)
    }
}

unsafe fn depth(track: usize) -> i32 {
    let symbol = DEPTH.load(Ordering::Acquire);
    if symbol.is_null() {
        return -1;
    }
    // SAFETY: exact V039/V040 IBFramesReady symbol, same live AudioTrack
    // as latency_ex. ClientProxy::getFramesFilled returns the queued frames.
    unsafe {
        core::mem::transmute::<*mut c_void, unsafe extern "C" fn(usize) -> i32>(symbol)(track)
    }
}

unsafe fn guidance(which: u32, track: usize, player: *const i64, bytes: usize) {
    if ACTIVE.0.load(Ordering::Acquire) & voice::bit(which) == 0 {
        return;
    }
    // SAFETY: audio adapters provide their live player, which owns the
    // current AudioTrack at +20 and the four setup words at +0..12.
    let (spec, original) = unsafe {
        (
            player.cast::<[u32; 4]>().read_unaligned(),
            player.cast::<u32>().add(5).read_unaligned(),
        )
    };
    if original as usize != track {
        return;
    }
    voice::STATS.prime(
        which,
        spec,
        bytes as u32,
        || {
            // SAFETY: caller owns this track until the original write returns.
            unsafe { depth(track) }
        },
        |samples| {
            let symbol = WRITE.load(Ordering::Acquire);
            if symbol.is_null() || ACTIVE.0.load(Ordering::Acquire) & voice::bit(which) == 0 {
                return -1;
            }
            // SAFETY: unhooked libmedia write symbol, same track. The zeros
            // remain readable through the entire synchronous call.
            unsafe {
                core::mem::transmute::<
                    *mut c_void,
                    unsafe extern "C" fn(usize, *const u16, u32) -> i32,
                >(symbol)(
                    track,
                    samples.as_ptr(),
                    core::mem::size_of_val(samples) as u32,
                )
            }
        },
    );
}

pub(crate) unsafe extern "C" fn frame(
    which: u32,
    owner: usize,
    stamp: *const i64,
    argument: usize,
) -> i32 {
    if owner == 0 || stamp.is_null() {
        return 0;
    }
    if matches!(which, 5 | 21) {
        // SAFETY: only the voice adapters pass the current player as stamp.
        unsafe { guidance(which, owner, stamp, argument) };
        return 0;
    }
    if !ACTIVE.load(Ordering::Acquire) {
        return 0;
    }
    // SAFETY: The corresponding caller has an initialized eight-byte PTS
    // in its live stack frame or audio buffer. No alignment is assumed.
    let pts = unsafe { stamp.read_unaligned() };
    if pts <= 0 && !matches!(which, 4 | 20) {
        return 0;
    }
    let Some(now) = now_ms() else { return 0 };
    let token = REVISION.load(Ordering::Acquire);
    let entry = argument as *const i64;
    let (session, original, lag, fill) = match which {
        0 if !entry.is_null() => {
            // SAFETY: The stock input thread owns this VideoFrame across
            // queueInputBuffer. Its timestamp starts at byte 0, id at 8.
            let (id, source) = unsafe {
                (
                    entry.add(1).cast::<u32>().read_unaligned(),
                    entry.read_unaligned(),
                )
            };
            (id, source, -1, None)
        }
        1 => (0, 0, -1, None),
        4 | 20 if !entry.is_null() => {
            // SAFETY: The queued AudioBuffer owns session id at byte 12.
            // Only the audio write adapters pass a track in owner.
            let id = unsafe { entry.cast::<u32>().add(3).read_unaligned() };
            let lag = if pts > 0 {
                // SAFETY: Only the audio variants carry the live track pointer.
                unsafe { latency(owner) }
            } else {
                -1
            };
            // SAFETY: AudioBuffer::size and the live track are valid for
            // this write. The compressed AAC byte size is never used as PCM.
            let input = unsafe { entry.cast::<u32>().add(2).read_unaligned() };
            // SAFETY: the track is still owned by the OEM audio worker.
            let queued = unsafe { depth(owner) };
            let fill = super::clock::Fill::measured(which as u8, queued, input);
            (id, 0, lag, fill)
        }
        _ => return 0,
    };
    let mut receipt = None;
    let delay = CELL.with(false, |s: &mut State| {
        if token != REVISION.load(Ordering::Acquire) {
            return 0;
        }
        if !s.active(now) {
            ACTIVE.store(false, Ordering::Release);
            return 0;
        }
        let grant = 1250i64.saturating_sub(now.saturating_sub(s.guard)).max(0) as i32;
        match which as u8 {
            0 if s.video.id == Some(session) => {
                let request = s.sync.input_wait(
                    super::clock::Video::new(owner, pts, original, now),
                    &s.media.options,
                    &s.video.options,
                    &mut s.count,
                );
                if request > 0 {
                    receipt = Some((s.generation, s.count.starts));
                    return request.min(grant);
                }
                s.sync.enqueue(owner, pts, original, now);
            }
            1 => {
                let request = s.sync.release(
                    owner,
                    pts,
                    now,
                    &s.media.options,
                    &s.video.options,
                    &mut s.count,
                );
                if request > 0 {
                    receipt = Some((s.generation, s.count.video));
                }
                return request.min(grant);
            }
            ch @ (PCM | AAC) if s.media.id == Some(session) && s.media.service == ch => {
                s.audio_at(owner, pts, now, lag, fill);
            }
            _ => {}
        }
        0
    });
    let (Some(wait), Some((epoch, serial))) = (delay, receipt) else {
        return 0;
    };
    let current = || token == REVISION.load(Ordering::Acquire) && ACTIVE.load(Ordering::Acquire);
    let argument = if which == 0 {
        SLEEP.load(Ordering::Acquire) as usize
    } else {
        argument
    };
    let (elapsed, ok) = if argument == 0 {
        (0, false)
    } else {
        // SAFETY: the verified release PLT entry or the same libc symbol
        // resolved by the pinned receiver for the input worker.
        let sleep =
            unsafe { core::mem::transmute::<usize, unsafe extern "C" fn(u32) -> i32>(argument) };
        super::timing::pace(now, wait, now_ms, current, |us| {
            // SAFETY: no lock is held and each wait is bounded to 5 ms.
            unsafe { sleep(us) == 0 }
        })
    };
    CELL.with(false, |s| {
        if s.generation != epoch {
            return;
        }
        if which == 0 && s.count.starts == serial {
            let queued = now.saturating_add(i64::from(elapsed.max(0)));
            let same = current() && s.active(queued) && s.video.id == Some(session);
            s.sync.input_applied(&mut s.count, elapsed, ok && same);
            if same {
                s.sync.enqueue(owner, pts, original, queued);
            }
        } else if which == 1 && s.count.video == serial {
            s.sync.applied(&mut s.count, elapsed, ok && current());
        }
    });
    elapsed.max(0)
}
