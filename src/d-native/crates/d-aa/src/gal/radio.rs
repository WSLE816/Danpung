//! The GAL radio service is a view of the current OEM receiver. It does not
//! acquire audio focus, select an AV source, mute the car or write presets.
//! All fields belong to one open channel. The Java adapter replaces the
//! entire frame on close, so a delayed measurement cannot reach a successor.
use crate::control::encode::Writer;
use crate::protobuf::{Reader, Wire};
use core::mem::MaybeUninit;
use d_kitkat_rt::jni::ByteArray;

pub(super) const RADIO_NAME: &[u8] = b"\x0a\x0e\x08\x17\x62\x0a\x0a\x08dpradio:";
// ChannelDescriptor.7 -> RadioChannelConfig.2 -> two RadioBandGroup messages.
pub(super) const RADIO: &[u8; 16] = &[10, 14, 8, 23, 58, 10, 18, 8, 10, 2, 8, 2, 10, 2, 8, 1];
type Frame = [i32; 64];
// 0..15 platform readings. 32..63 optional, validated FM scan cache.
const REVISION: usize = 15;
const REQUEST: usize = 16;
const RECEIVED: usize = 17;
const LAST: usize = 18;
const CURRENT: usize = 19;
const MUTE: usize = 20;
const FOCUS: usize = 21;
const TARGET: usize = 22;
const PREVIOUS: usize = 23;
const DEADLINE: usize = 24;
const BAND: usize = 25;
const RESULT: usize = 26;
const OUTPUT: usize = 27;
const SETTING: usize = 28;
const FREQ: usize = 29;
const RATE: usize = 30;
const LAST_CMD: usize = 31;
const LIST: i32 = 1;
const INFO: i32 = 2;
const STATUS: i32 = 4;
const MUTE_STATE: i32 = 8;
const UP: i32 = 1;
const DOWN: i32 = 2;
const MUTE_REQUEST: i32 = 3;
const UNSUPPORTED: i32 = 4;

// Intentionally omit frequency, station IDs and content. OPEN means a
// polling callback ran on the admitted channel, not that a phone showed a UI.
pub(super) struct Activity {
    pub advertised: i32,
    pub open: i32,
    pub requests: i32,
    pub calls: i32,
    pub confirmed: i32,
    pub rejected: i32,
}
impl Activity {
    pub(super) const fn empty() -> Self {
        Self {
            advertised: 0,
            open: 0,
            requests: 0,
            calls: 0,
            confirmed: 0,
            rejected: 0,
        }
    }
}
#[cfg(target_os = "android")]
pub(super) fn track(event: i32) {
    super::with(|l| {
        if !l.high {
            return;
        }
        let r = &mut l.radio;
        let count = match event {
            0 => {
                r.advertised = 1;
                l.dirty = true;
                return;
            }
            1 if r.open == 0 => {
                r.open = 1;
                l.dirty = true;
                return;
            }
            2 => &mut r.requests,
            3 => &mut r.calls,
            4 => &mut r.confirmed,
            5 => &mut r.rejected,
            _ => return,
        };
        *count = count.saturating_add(1);
        l.dirty = true;
    });
}
#[cfg(not(target_os = "android"))]
fn track(_: i32) {}

fn valid(khz: i32) -> bool {
    ((87500..=108000).contains(&khz) && khz % 100 == 0)
        || ((531..=1602).contains(&khz) && khz % 9 == 0)
}
fn decode(body: &[u8]) -> Option<i32> {
    let ([hi, lo], bytes) = body.split_first_chunk::<2>()?;
    let mut budget = 24;
    let mut r = Reader::new(bytes, &mut budget);
    let (1, payload) = r.next(2)? else {
        return None;
    };
    if !r.buf.is_empty() {
        return None;
    }
    match u16::from_be_bytes([*hi, *lo]) {
        0x801c if matches!(payload, Wire::Var(0 | 1)) => Some(MUTE_REQUEST),
        0x8021 if matches!(payload, Wire::Var(0 | 1)) => Some(UNSUPPORTED),
        0x8022 => match payload {
            Wire::Var(1) => Some(UP),
            Wire::Var(2) => Some(DOWN),
            _ => None,
        },
        0x801e => {
            let mut selector = r.message(payload)?;
            let mut primary = None;
            while !selector.buf.is_empty() {
                match selector.next(2)? {
                    (1, Wire::Blob(bytes)) => primary = Some(bytes),
                    (2, Wire::Blob(_)) => {}
                    _ => return None,
                }
            }
            let mut id = Reader::new(primary?, &mut budget);
            let mut amfm = false;
            let mut frequency = None;
            while !id.buf.is_empty() {
                match id.next(6)? {
                    (1, Wire::Var(1)) => amfm = true,
                    (2, Wire::Var(khz)) => frequency = Some(i32::try_from(khz).ok()?),
                    _ => return None,
                }
            }
            let khz = frequency?;
            (amfm && valid(khz)).then_some(khz)
        }
        _ => None,
    }
}
fn admit(w: &Frame) -> bool {
    w[0] == 1 && matches!(w[1], 1 | 2) && w[2] == 0 && w[3] == 1
}
fn age(now: i32, last: i32) -> i32 {
    now.wrapping_sub(last)
}
fn accept(w: &mut Frame, body: &[u8], now: i32) -> i32 {
    let Some(request) = decode(body) else {
        return 0;
    };
    if w[REQUEST] != 0 || w[TARGET] != 0 || w[OUTPUT] & STATUS != 0 {
        return 0;
    }
    w[REQUEST] = request;
    w[RECEIVED] = now;
    1
}
#[cfg(target_os = "android")]
static OFFER: core::sync::atomic::AtomicU32 = core::sync::atomic::AtomicU32::new(0);

#[cfg(target_os = "android")]
pub(super) fn can_offer() -> bool {
    let claim = OFFER.load(core::sync::atomic::Ordering::Acquire);
    let mode = if claim & 1 == 0 { 1 } else { 2 };
    claim != 0 && super::arm::radio(mode) == claim & !1
}

fn revision(mode: i32) -> i32 {
    #[cfg(target_os = "android")]
    {
        super::arm::radio(mode) as i32
    }
    #[cfg(not(target_os = "android"))]
    {
        mode
    }
}

// Check on admission and again on every JNI exit that can result in a
// response or vehicle call. A changed mode requires a fresh open channel.
fn authorized(w: &Frame) -> bool {
    w[REVISION] != 0 && w[REVISION] == revision(w[SETTING])
}

fn ready(w: &Frame) -> bool {
    admit(w) && w[SETTING] == w[1]
}
fn reading(w: &Frame) -> Option<i32> {
    if !ready(w) || w[6] != 0 || !matches!(w[7], 0 | 1) {
        return None;
    }
    let raw = match (w[4], w[5]) {
        (2, 38) => w[8],
        (3, 38) => w[9],
        (4, 39) => w[10],
        _ => return None,
    };
    let khz = if w[4] == 4 {
        if !(531..=1602).contains(&raw) {
            return None;
        }
        raw
    } else {
        match raw {
            8750..=10800 => raw.saturating_mul(10),
            87500..=108000 => raw,
            _ => return None,
        }
    };
    valid(khz).then_some(khz)
}

fn answered(w: &mut Frame, status: i32) {
    w[TARGET] = 0;
    w[OUTPUT] |= STATUS | INFO;
    w[RESULT] = status;
}

// Output commands 1/2 seek, 3/4 preset, 5 same-band direct tune.
#[inline(never)]
fn sample(w: &mut Frame, now: i32, started: i32) -> i32 {
    w[LAST] = now;
    let fresh = (0..=500).contains(&age(now, started));
    let reading = reading(w).filter(|_| fresh);
    let current = reading.unwrap_or(0);
    let focus = i32::from(reading.is_some());
    if w[CURRENT] != current || w[FOCUS] != focus || w[MUTE] != w[7] {
        w[OUTPUT] |= INFO;
        if current > 0 {
            w[OUTPUT] |= LIST;
        }
    }
    w[CURRENT] = current;
    w[MUTE] = w[7];
    w[FOCUS] = focus;
    if w[TARGET] != 0 {
        if current == 0 || w[BAND] != w[4] {
            answered(w, 4);
        } else if !(0..=3500).contains(&age(now, w[DEADLINE])) {
            answered(w, 3);
        } else if (w[TARGET] < 0 && current != w[PREVIOUS]) || current == w[TARGET] {
            answered(w, 1);
        }
        return 0;
    }
    let pending = w[REQUEST];
    if pending == 0 {
        return 0;
    }
    if age(started, w[RECEIVED]) < 0 {
        return 0;
    }
    w[REQUEST] = 0;
    if pending == MUTE_REQUEST || pending == UNSUPPORTED {
        w[OUTPUT] |= INFO;
        if pending == MUTE_REQUEST && matches!(w[MUTE], 0 | 1) {
            w[OUTPUT] |= MUTE_STATE;
        }
        return 0;
    }
    if current == 0
        || w[11] != 0
        || w[12] != 1
        || w[13] != 0
        || w[7] != 0
        || !(0..=900).contains(&age(now, w[RECEIVED]))
        || (w[LAST_CMD] != 0 && age(now, w[RATE]) < 600)
    {
        answered(w, 4);
        return 0;
    }
    let command = match pending {
        UP | DOWN if w[SETTING] == 1 => pending,
        UP | DOWN if w[14] == 1 => pending.saturating_add(2),
        x if valid(x) && (x < 2000) == (current < 2000) => {
            if x == current {
                answered(w, 1);
                return 0;
            }
            w[FREQ] = if (w[4] == 2 && w[8] < 87500) || (w[4] == 3 && w[9] < 87500) {
                x / 10
            } else {
                x
            };
            5
        }
        _ => {
            answered(w, 2);
            return 0;
        }
    };
    w[LAST_CMD] = command;
    w[RATE] = now;
    w[TARGET] = if command == 5 { pending } else { -1 };
    w[PREVIOUS] = current;
    w[DEADLINE] = now;
    w[BAND] = w[4];
    command
}

fn program(w: &mut Writer<'_>, khz: i32) -> Option<()> {
    w.message(1, |info| {
        info.message(1, |selector| {
            selector.message(1, |id| {
                id.number(2, khz)?;
                id.number(1, 1)
            })
        })
    })
}

fn encode<'a>(state: &mut Frame, out: &'a mut [u8]) -> Option<&'a [u8]> {
    let mut w = Writer::new(out);
    let khz = state[CURRENT];
    let (id, bit) = if state[OUTPUT] & STATUS != 0 {
        w.number(1, state[RESULT])?;
        (0x1f, STATUS)
    } else if state[OUTPUT] & MUTE_STATE != 0 {
        w.number(1, state[MUTE])?;
        (0x1d, MUTE_STATE)
    } else if state[OUTPUT] & LIST != 0 {
        if khz >= 87500 {
            for (i, &freq) in state.get(32..)?.iter().enumerate() {
                let value = if (8750..=10800).contains(&freq) {
                    freq.saturating_mul(10)
                } else {
                    freq
                };
                if value >= 87500
                    && value != khz
                    && valid(value)
                    && !state.get(32..32usize.checked_add(i)?)?.contains(&freq)
                {
                    program(&mut w, value)?;
                }
            }
        }
        if khz > 0 {
            program(&mut w, khz)?;
        }
        (0x1a, LIST)
    } else if state[OUTPUT] & INFO != 0 {
        w.number(3, state[FOCUS])?;
        if matches!(state[MUTE], 0 | 1) {
            w.number(2, state[MUTE])?;
        }
        if khz > 0 {
            program(&mut w, khz)?;
        }
        (0x1b, INFO)
    } else {
        return None;
    };
    w.prepend(&[0x80, id])?;
    state[OUTPUT] &= !bit;
    w.finish()
}
pub(crate) fn bridge(
    op: i32,
    row: &mut [i32],
    bytes: Option<&ByteArray<'_>>,
    now: i64,
    aux: i64,
) -> Option<i32> {
    let w: &mut Frame = row.try_into().ok()?;
    if now < 0 {
        return None;
    }
    let tick = now as i32;
    if op != 224 && (!ready(w) || !authorized(w)) {
        w[REVISION] = 0;
        w[REQUEST] = 0;
        w[TARGET] = 0;
        w[OUTPUT] = 0;
        return Some(-1);
    }
    match op {
        224 => {
            if !admit(w) {
                return Some(0);
            }
            let stamp = revision(w[1]);
            if stamp == 0 {
                return Some(0);
            }
            w[SETTING] = w[1];
            w[REVISION] = stamp;
            #[cfg(target_os = "android")]
            OFFER.store(
                (stamp as u32) | u32::from(w[SETTING] == 2),
                core::sync::atomic::Ordering::Release,
            );
            Some(1)
        }
        225 => {
            let mut raw = [MaybeUninit::uninit(); 256];
            let accepted = accept(w, bytes?.read_all(&mut raw).ok()?, tick);
            if accepted == 1 {
                track(2);
            }
            Some(accepted)
        }
        226 => {
            let initial = w[LAST] == 0;
            if initial {
                track(1);
            }
            let request = w[REQUEST] != 0 || w[TARGET] != 0;
            Some(if initial || request || age(tick, w[LAST]) >= 1500 {
                1 | if w[SETTING] == 2 { 2 } else { 0 }
                    | if initial || (w[CURRENT] == 0 && !request) {
                        4
                    } else {
                        0
                    }
            } else {
                0
            })
        }
        227 => Some(sample(w, tick, aux as i32)),
        228 => {
            if w[TARGET] != 0 {
                if aux == 1 {
                    track(3);
                } else {
                    answered(w, 2);
                }
            }
            Some(1)
        }
        229 => {
            if w[OUTPUT] == 0 {
                return Some(0);
            }
            let mut buf = [0u8; 640];
            let tx = encode(w, &mut buf)?;
            bytes?.write(0, tx).ok()?;
            if tx.get(1) == Some(&0x1f) {
                track(if w[RESULT] == 1 { 4 } else { 5 });
            }
            Some(tx.len() as i32)
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn vehicle() -> Frame {
        let mut w = [0; 64];
        w[0] = 1;
        w[1] = 1;
        w[3] = 1;
        w[4] = 2;
        w[5] = 38;
        w[8] = 9530;
        w[12] = 1;
        w[SETTING] = 1;
        w[REVISION] = 1;
        w
    }
    #[test]
    fn revoked_channel_discards_a_pending_tune_and_never_reopens_on_poll() {
        let mut w = vehicle();
        assert_eq!(bridge(224, &mut w, None, 0, 0), Some(1));
        assert_eq!(accept(&mut w, &tune(95500), 100), 1);
        w[REVISION] += 2;
        assert_eq!(bridge(227, &mut w, None, 103, 101), Some(-1));
        assert_eq!((w[REQUEST], w[TARGET], w[OUTPUT]), (0, 0, 0));
        assert_eq!(bridge(226, &mut w, None, 200, 200), Some(-1));
        assert_eq!(bridge(229, &mut w, None, 200, 200), Some(-1));
    }

    fn tune(khz: u32) -> [u8; 12] {
        [
            128,
            30,
            10,
            8,
            10,
            6,
            8,
            1,
            16,
            (khz as u8 & 127) | 128,
            ((khz >> 7) as u8 & 127) | 128,
            (khz >> 14) as u8,
        ]
    }
    #[test]
    fn strict_service_and_channel_guard() {
        let mut block = [0; 18];
        block[1] = 6;
        block[2..].copy_from_slice(RADIO_NAME);
        let mut dup = [block.as_slice(), RADIO_NAME].concat();
        let mut foreign = [block.as_slice(), &[10, 4, 8, 12, 58, 0]].concat();
        for a in [&mut dup, &mut foreign] {
            let before = a.clone();
            assert_eq!(crate::gal::declare_radio(a), None);
            assert_eq!(*a, before)
        }
        assert!(crate::gal::declare_radio(&mut block).is_some());
        assert_eq!(&block[2..], RADIO.as_slice());
        assert!(crate::gal::declare_radio(&mut block).is_none());
        for (pos, other) in [
            (0, 0),
            (1, 0),
            (2, 1),
            (3, 0),
            (4, 4),
            (5, 39),
            (6, 1),
            (7, 1),
            (8, 0),
            (11, 1),
            (12, 0),
            (13, 1),
        ] {
            let mut w = vehicle();
            w[pos] = other;
            assert_eq!(accept(&mut w, &tune(101300), 100), 1);
            assert_eq!(sample(&mut w, 104, 100), 0, "{pos}");
            assert_ne!(w[RESULT], 1);
        }
    }
    #[test]
    fn frequency_units_and_result_need_readback() {
        let mut w = vehicle();
        let mut buf = [0; 640];
        assert_eq!(decode(&tune(101300)), Some(101300));
        assert_eq!(decode(&tune(101301)), None);
        assert_eq!(decode(&tune(108100)), None);
        let mut hd = tune(100700);
        hd[7] = 3;
        assert_eq!(decode(&hd), None);
        for n in 0..tune(101300).len() {
            assert_eq!(decode(&tune(101300)[..n]), None);
        }
        assert_eq!(sample(&mut w, 500, 480), 0);
        assert_eq!(&encode(&mut w, &mut buf).unwrap()[..2], &[128, 26]);
        assert_eq!(&encode(&mut w, &mut buf).unwrap()[..2], &[128, 27]);
        assert_eq!(accept(&mut w, &tune(101300), 700), 1);
        assert_eq!(sample(&mut w, 710, 709), 5);
        assert_eq!(w[FREQ], 10130);
        assert!(encode(&mut w, &mut buf).is_none());
        assert_eq!(sample(&mut w, 800, 789), 0);
        assert_eq!(w[RESULT], 0);
        w[8] = 10130;
        assert_eq!(sample(&mut w, 1011, 995), 0);
        assert_eq!(encode(&mut w, &mut buf), Some(&[128, 31, 8, 1][..]));
        assert_eq!(accept(&mut w, &[128, 34, 8, 2], 1800), 1);
        assert_eq!(sample(&mut w, 1810, 1801), DOWN);
        assert_eq!(sample(&mut w, 5311, 5310), 0);
        assert_eq!(encode(&mut w, &mut buf), Some(&[128, 31, 8, 3][..]));
        let mut am = vehicle();
        am[4] = 4;
        am[5] = 39;
        am[10] = 711;
        assert_eq!(accept(&mut am, &tune(101300), 1), 1);
        assert_eq!(sample(&mut am, 20, 10), 0);
        assert_eq!(am[RESULT], 2);
        am[OUTPUT] = 0;
        assert_eq!(
            accept(&mut am, &[128, 30, 10, 7, 10, 5, 8, 1, 16, 0xbe, 0x05], 100),
            1
        );
        assert_eq!(sample(&mut am, 200, 180), 5);
        assert_eq!(am[FREQ], 702);
    }
    #[test]
    fn no_cross_session_preset_or_mute_side_effect() {
        let mut w = vehicle();
        w[SETTING] = 2;
        w[1] = 2;
        assert_eq!(accept(&mut w, &[128, 34, 8, 1], 1), 1);
        assert_eq!(sample(&mut w, 30, 29), 0);
        w[OUTPUT] = 0;
        w[14] = 1;
        assert_eq!(accept(&mut w, &[128, 34, 8, 1], 40), 1);
        assert_eq!(sample(&mut w, 41, 40), 3);
        w[1] = 0;
        assert_eq!(sample(&mut w, 90, 80), 0);
        assert_eq!(w[RESULT], 4);
        let mut w = vehicle();
        let mut b = [0; 64];
        assert_eq!(accept(&mut w, &[128, 28, 8, 1], 1), 1);
        assert_eq!(sample(&mut w, 34, 28), 0);
        assert_eq!(encode(&mut w, &mut b), Some(&[128, 29, 8, 0][..]));
        assert_eq!(accept(&mut w, &[128, 33, 8, 1], 40), 1);
        assert_eq!(sample(&mut w, 70, 55), 0);
        assert_eq!(accept(&mut w, &tune(100700), 90), 1);
        assert_eq!(sample(&mut w, 1191, 1150), 0);
        assert_eq!(w[RESULT], 4);
    }
}
