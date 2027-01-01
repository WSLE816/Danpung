// SPDX-License-Identifier: GPL-3.0-or-later
//! Receive the same bounded BEGIN/CHUNK/COMMIT/END envelope emitted by
//! nav.rs. A commit becomes eligible to suppress legacy callbacks only
//! after both the wire check and the semantic parser have succeeded.
use core::{ffi::c_void, mem::MaybeUninit};
use d_common::{crc32, Sha256Blocks};
use d_kitkat_rt::{
    jni::{ByteArray, JniEnv, JniLocalFrameGuard},
    record,
    words::Record,
};
const BEGIN: i32 = 0x70;
const COMMIT: i32 = 0x72;
const END: i32 = 0x73;
const ARM: i32 = 0x75;
const SUPPRESS: i32 = 0x76;
const HOLD: i32 = 0x77;
const ASSEMBLING: i32 = 0x78;
const APPLY: i32 = 0x79;
const DIGEST: i32 = 0x7a;
const SNAPSHOT: i32 = 0x7b;
const KEEP: i32 = 0x7c;
const STATE: i32 = 0x8006;
const POSITION: i32 = 0x8007;
const MAX_BYTES: i32 = 16384;
const MAX_HEX: usize = 512;
pub(super) const WINDOW: i64 = 2000;
pub(super) const FRESH: i64 = 15_000;
const HELD: i64 = 600_000;

const IDLE: i32 = 0;
const RECEIVING: i32 = 1;
const COMPLETE: i32 = 2;
const ACTIVE: i32 = 3;
const EXISTS: i32 = 1;
const KEPT: i32 = 2;
const REPLACED: i32 = 4;
const CHANGED: i32 = 8;
const NEW_EPOCH: i32 = 1;
const NEXT_STEP: i32 = 2;
const SAME_STEP: i32 = 3;
const FIX: i32 = 4;
const LOST: i32 = 5;

fn digit(v: u8) -> Option<u8> {
    match v {
        b'0'..=b'9' => Some(v.wrapping_sub(b'0')),
        b'a'..=b'f' => Some(v.wrapping_sub(b'a').wrapping_add(10)),
        b'A'..=b'F' => Some(v.wrapping_sub(b'A').wrapping_add(10)),
        _ => None,
    }
}
fn decode(text: &[u16], dst: &mut [u8]) -> Option<usize> {
    let (pairs, odd) = text.as_chunks::<2>();
    if pairs.is_empty() || !odd.is_empty() || text.len() > MAX_HEX {
        return None;
    }
    for (&[hi, lo], byte) in pairs.iter().zip(dst.get_mut(..pairs.len())?) {
        *byte = digit(u8::try_from(hi).ok()?)? << 4 | digit(u8::try_from(lo).ok()?)?;
    }
    Some(pairs.len())
}

// A receiver may temporarily substitute a confirmed step for a road
// rename. A subsequent POSITION restores the saved generation before
// applying the fix. Counters only change after a semantic commit.
record!(Route {
    epoch: i64,
    generation: i64,
    step: i64,
    state_at: i64,
    position_at: i64,
    last_at: i64,
    saved_step: i64,
    renamed: bool,
    positioned: bool
});
impl Route {
    fn apply(&mut self, action: i32, now: i64, next_epoch: i64) {
        match action {
            NEW_EPOCH => {
                self.epoch = next_epoch;
                self.generation = 1;
                self.step = 1;
            }
            NEXT_STEP => {
                self.generation = self.generation.wrapping_add(1);
                self.step = (if self.renamed {
                    self.saved_step
                } else {
                    self.step
                })
                .wrapping_add(1);
            }
            FIX | LOST if self.renamed => self.step = self.saved_step,
            _ => {}
        }
        self.renamed = false;
        if matches!(action, NEW_EPOCH | NEXT_STEP | LOST) {
            self.position_at = 0;
            self.positioned = false
        }
        if action == FIX {
            self.position_at = now;
            self.positioned = true
        }
        if action != LOST {
            self.last_at = now
        }
        if matches!(action, NEW_EPOCH | NEXT_STEP | SAME_STEP) {
            self.state_at = now
        }
    }
    // The semantic parser chose primary and lane independently of step zero.
    // Only an eligible step zero owns the current distance and ETA. A position
    // carrying a duration without a distance remains useful for this step.
    fn view(&self, now: i64, args: &mut [i32; 5]) -> i32 {
        let status = self.snapshot(now);
        let [count, primary, lane, meters, present] = *args;
        let current = status != 0 && (1..=64).contains(&count);
        let measured = current && status == 3 && present == 1;
        let index = |i| {
            if current && (0..count).contains(&i) {
                i
            } else {
                -1
            }
        };
        *args = [
            index(0),
            index(primary),
            index(lane),
            if measured { meters } else { -1 },
            i32::from(measured),
        ];
        status
    }

    fn snapshot(&self, now: i64) -> i32 {
        if !(0..=FRESH).contains(&now.saturating_sub(self.last_at)) {
            return 0;
        }
        if self.positioned && (0..=FRESH).contains(&now.saturating_sub(self.position_at)) {
            3
        } else {
            1
        }
    }
}

record!(Envelope {
    phase: i32,
    kind: i32,
    length: i32,
    crc: i32,
    used: i32,
    at: i64,
    held: bool,
    armable: bool,
    suppress: bool
});
impl Envelope {
    fn fresh(&self, now: i64) -> bool {
        (0..=WINDOW).contains(&now.saturating_sub(self.at))
    }
    fn begin(&mut self, kind: i32, length: i32, crc: i32, now: i64) -> Option<i32> {
        if !matches!(kind, STATE | POSITION)
            || !(0..=MAX_BYTES).contains(&length)
            || self.phase != IDLE && !(self.held && self.phase == RECEIVING && !self.fresh(now))
        {
            return None;
        }
        *self = Self {
            phase: RECEIVING,
            kind,
            length,
            crc,
            at: now,
            held: self.held,
            ..Self::default()
        };
        Some(1)
    }
    fn end(&mut self, kind: i32, length: i32, crc: i32) -> Option<i32> {
        if !matches!(kind, STATE | POSITION) || self.phase == RECEIVING {
            return None;
        }
        if self.phase == IDLE {
            if crc != 0 {
                return None;
            }
        } else if kind != self.kind || length != self.length || crc != self.crc {
            return None;
        }
        self.drop_wire();
        Some(1)
    }
    fn drop_wire(&mut self) {
        self.phase = IDLE;
        self.armable = false;
        self.suppress = false;
    }
    fn matches(&self, kind: i32, crc: i32, now: i64) -> bool {
        self.phase == RECEIVING && kind == self.kind && crc == self.crc && self.fresh(now)
    }
    fn chunk(&mut self, offset: i32, text: &[u16], dst: &mut [u8]) -> Option<usize> {
        if offset != self.used || offset < 0 || !(1..=MAX_BYTES).contains(&self.length) {
            return None;
        }
        let n = decode(text, dst)?;
        let end = offset.checked_add(n as i32)?;
        if end > self.length {
            return None;
        }
        self.used = end;
        Some(n)
    }
    fn commit(&mut self, length: i32, body: &[u8], now: i64) -> Option<i32> {
        if self.used != length
            || self.length != length
            || body.len() as i32 != length
            || crc32(body) as i32 != self.crc
        {
            return None;
        }
        self.phase = COMPLETE;
        self.at = now;
        self.suppress = false;
        self.armable = false;
        Some(1)
    }
    fn apply(&mut self, flags: i32, now: i64, last: i64) -> Option<i32> {
        if self.phase != COMPLETE || self.at != now {
            return None;
        }
        let age = if !self.held {
            FRESH
        } else if flags & KEPT != 0 {
            i64::MAX
        } else {
            HELD
        };
        let live = flags & EXISTS != 0 && (0..=age).contains(&now.saturating_sub(last));
        let choice = match self.kind {
            STATE if !live || flags & REPLACED != 0 => NEW_EPOCH,
            STATE if flags & CHANGED != 0 => NEXT_STEP,
            STATE => SAME_STEP,
            POSITION if !live => LOST,
            POSITION => FIX,
            _ => return None,
        };
        self.phase = ACTIVE;
        self.armable = choice != LOST;
        self.held = false;
        Some(choice)
    }
    fn control(&mut self, op: i32, now: i64, flags: i32) -> Option<i32> {
        let fresh = self.fresh(now);
        match op {
            ARM => {
                if self.phase != ACTIVE || !self.armable || flags & EXISTS == 0 || !fresh {
                    return Some(0);
                }
                self.suppress = true;
                Some(1)
            }
            SUPPRESS => {
                if self.suppress && !fresh {
                    self.armable = false;
                    self.suppress = false
                }
                Some(i32::from(self.suppress))
            }
            HOLD => {
                self.held = true;
                if !fresh {
                    self.drop_wire()
                }
                Some(i32::from(self.phase == RECEIVING))
            }
            ASSEMBLING => Some(i32::from(self.phase == RECEIVING && fresh)),
            _ => None,
        }
    }
}

// One complete, bounded CHUNK from the receiver's monitor. No Java
// string, body or array reference survives the call. Decode into a local
// block and check the whole interval before touching the receiver's body.
// The independent COMMIT checksum and semantic parser remain mandatory.
pub(super) unsafe extern "system" fn native_route_chunk(
    env: JniEnv,
    _: *mut c_void,
    state: *mut c_void,
    body: *mut c_void,
    text: *mut c_void,
    now: i64,
) -> i32 {
    let read = || {
        // SAFETY: state is the live int[] of this JNI call.
        let (frame, state) = unsafe { JniLocalFrameGuard::with_words(&env, state) }.ok()?;
        if state.length() != 36 || now < 0 {
            return None;
        }
        let mut storage = [MaybeUninit::uninit(); 36];
        let words = state.read_all(&mut storage).ok()?;
        let (args, memory) = words.split_first_chunk_mut::<5>()?;
        let (wire, history) = memory.split_at_mut_checked(10)?;
        let mut s = Envelope::get(&mut wire.iter())?;
        let [kind, offset, crc, chars, _] = *args;
        if !s.matches(kind, crc, now) || !(1..=MAX_HEX as i32).contains(&chars) {
            return None;
        }
        Route::get(&mut history.iter())?;
        // SAFETY: body is the byte[] of this same JNI call.
        let dest = unsafe { ByteArray::open(&env, body) }.ok()?;
        if dest.length() != s.length {
            return None;
        }
        let mut units = [0u16; MAX_HEX];
        // SAFETY: the registered third parameter is a live String or null.
        let text = unsafe { frame.string_units(text, &mut units) }.ok()?;
        if text.len() != chars as usize {
            return None;
        }
        let mut decoded = [0; MAX_HEX / 2];
        let n = s.chunk(offset, text, &mut decoded)?;
        s.put(&mut wire.iter_mut())?;
        args[0] = offset;
        args[1] = n as i32;
        // If either JNI write fails, the caller discards the entire stream.
        dest.write(offset, decoded.get(..n)?).ok()?;
        state.write(0, words).ok()?;
        Some(1)
    };
    read().unwrap_or(-1)
}

#[inline(never)]
fn verify<const N: usize>(
    s: &mut Envelope,
    b: &ByteArray<'_>,
    length: i32,
    now: i64,
) -> Option<i32> {
    let mut buf = [MaybeUninit::uninit(); N];
    s.commit(length, b.read_all(&mut buf).ok()?, now)
}

fn digest(b: &ByteArray<'_>, v: &mut [i32]) -> Option<i32> {
    if v.len() != 64 {
        return None;
    }
    let mut bytes = [MaybeUninit::uninit(); 1024];
    let mut hash = Sha256Blocks::default();
    let mut start = 0;
    while b.length().checked_sub(start)? > 1024 {
        hash.update(b.read(start, &mut bytes).ok()?.as_chunks::<64>().0);
        start = start.checked_add(1024)?;
    }
    let size = b.length().checked_sub(start)? as usize;
    let last = b.read(start, bytes.get_mut(..size)?).ok()?;
    for (byte, pair) in hash.finish(last).into_iter().zip(v.as_chunks_mut::<2>().0) {
        *pair = super::hex_byte(byte).map(i32::from);
    }
    Some(1)
}

// COMMIT acknowledges bytes independently of semantic validity. Return
// both the next 64-bit sequence and the bounded number used by log readers.
fn receipt(sequence: i64, args: &mut [i32; 5]) {
    let next = sequence.wrapping_add(1).max(1);
    let ticket = if sequence > 0 {
        // KitKat's DSO has no 64-bit division runtime. Each base-32
        // digit fits in u32 even at the maximum remainder.
        let value = sequence.wrapping_sub(1) as u64;
        let mut rem = 0u32;
        for shift in (0u32..13).rev() {
            let digit = value.wrapping_shr(shift.wrapping_mul(5)) as u32 & 31;
            rem = ((rem << 5) | digit) % 99_999_999;
        }
        rem.wrapping_add(1) as i32
    } else {
        0
    };
    args[0] = next as i32;
    args[1] = (next >> 32) as i32;
    args[2] = ticket;
}

#[inline(never)]
pub(super) fn dispatch(
    op: i32,
    v: &mut [i32],
    body: Option<&ByteArray<'_>>,
    now: i64,
    aux: i64,
) -> Option<i32> {
    if op == DIGEST {
        return digest(body?, v);
    }
    let (args, mem) = v.split_first_chunk_mut::<5>()?;
    let (wire, history) = mem.split_at_mut_checked(10)?;
    let mut s = Envelope::get(&mut wire.iter())?;
    let (history, reply) = history.split_at_mut_checked(16)?;
    let mut route = Route::get(&mut history.iter())?;
    // Never alias the transport kind/length/CRC: END may follow a snapshot
    // or the diagnostics callback with those same input words.
    if op == SNAPSHOT {
        let fields = reply.first_chunk_mut::<5>()?;
        let status = route.view(now, fields);
        // Eligibility is independent of a secondary step or its lane image.
        // The first bit still authorizes a position ETA, even without metres.
        if fields[0] == 0 && super::guidance::known(i32::try_from(aux).ok()?) {
            fields[4] |= 2;
        }
        return Some(status);
    }
    let [kind, length, crc, chars, flags] = *args;
    let result = match op {
        BEGIN if chars == 0 => s.begin(kind, length, crc, now)?,
        END => s.end(kind, length, crc)?,
        COMMIT if chars == 0 && s.matches(kind, crc, now) => {
            let bytes = body?;
            if bytes.length() != length {
                return None;
            }
            if length <= 1024 {
                verify::<1024>(&mut s, bytes, length, now)?
            } else {
                verify::<{ MAX_BYTES as usize }>(&mut s, bytes, length, now)?
            }
        }
        APPLY => {
            let action = s.apply(flags, now, route.last_at)?;
            route.apply(action, now, aux);
            action
        }
        KEEP => {
            if route.epoch != aux || route.epoch == 0 {
                return Some(0);
            }
            route.renamed = true;
            route.saved_step = route.step;
            route.step = now;
            1
        }
        _ => s.control(op, now, flags)?,
    };
    if op == COMMIT && aux > 0 {
        receipt(aux, reply.first_chunk_mut::<5>()?);
    }
    s.put(&mut wire.iter_mut())?;
    route.put(&mut history.iter_mut())?;
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn snapshot_preserves_distinct_roles_and_receipt_limits() {
        let mut route = Route::default();
        route.apply(NEW_EPOCH, 1, 1);
        let mut v = [3, 2, 1, 42, 1];
        assert_eq!(route.view(1, &mut v), 1);
        assert_eq!(v, [0, 2, 1, -1, 0]);
        route.apply(FIX, 10, 0);
        for (now, status, eligible) in [
            (9, 0, false),
            (10, 3, true),
            (15_010, 3, true),
            (15_011, 0, false),
        ] {
            v = [3, 2, 1, -1, 1];
            assert_eq!(route.view(now, &mut v), status);
            assert_eq!(
                v,
                if eligible {
                    [0, 2, 1, -1, 1]
                } else {
                    [-1, -1, -1, -1, 0]
                }
            );
        }
        v = [0, 0, 0, 20, 1];
        assert_eq!(route.view(10, &mut v), 3);
        assert_eq!(v, [-1, -1, -1, -1, 0]);
        v = [1, 1, -3, 0, 1];
        assert_eq!(route.view(10, &mut v), 3);
        assert_eq!(v, [0, -1, -1, 0, 1]);
        let mut state = 0x6531_24a0_4315_9ef2u64;
        for _ in 0..10_000 {
            state = state.wrapping_mul(6364136223846793005).wrapping_add(1);
            let seq = ((state >> 1) as i64).max(1);
            receipt(seq, &mut v);
            assert_eq!(v[2], ((seq - 1) % 99_999_999 + 1) as i32);
        }
        for seq in [1, 99_999_999, 100_000_000, 1i64 << 39, i64::MAX] {
            receipt(seq, &mut v);
            assert_eq!(
                i64::get(&mut v.iter()),
                Some(if seq == i64::MAX { 1 } else { seq + 1 })
            );
            assert_eq!(v[2], ((seq - 1) % 99_999_999 + 1) as i32);
        }
    }
    #[test]
    fn hex_accepts_either_case_but_never_truncates() {
        let mut dst = [0; MAX_HEX / 2];
        assert_eq!(decode(&b"aB00E1".map(u16::from), &mut dst), Some(3));
        assert_eq!(&dst[..3], &[0xab, 0, 0xe1]);
        assert_eq!(decode(&[48; 512], &mut dst), Some(256));
        assert_eq!(decode(&[48; 513], &mut dst), None);
        assert_eq!(decode(&[48; 514], &mut dst), None);
        assert_eq!(decode(&[103, 48], &mut dst), None);
        assert_eq!(decode(&[48, 0x130], &mut dst), None);
        assert_eq!(decode(&[49; 3], &mut dst), None);
        assert_eq!(decode(&[], &mut dst), None);
        assert_eq!(decode(&[48; 4], &mut [0; 1]), None);
    }
    #[test]
    fn hold_during_a_live_packet_keeps_the_matching_end() {
        let mut s = Envelope::default();
        let c = crc32(b"AB") as i32;
        assert_eq!(s.begin(STATE, 2, c, 1000), Some(1));
        assert_eq!(s.control(HOLD, 3000, 0), Some(1));
        assert!(s.matches(STATE, c, 3000));
        assert!(!s.matches(STATE, c, 3001));
        let mut dst = [0; 2];
        assert_eq!(s.chunk(0, &b"4142".map(u16::from), &mut dst), Some(2));
        assert_eq!(dst, *b"AB");
        assert_eq!(s.commit(2, b"AC", 3000), None);
        assert_eq!(s.commit(2, b"AB", 3000), Some(1));
        assert_eq!(s.control(ARM, 3000, EXISTS), Some(0));
        assert_eq!(s.apply(0, 3000, 0), Some(NEW_EPOCH));
        assert_eq!(s.control(ARM, 3000, EXISTS), Some(1));
        assert_eq!(s.control(HOLD, 5000, 0), Some(0));
        assert_eq!(s.control(SUPPRESS, 5000, 0), Some(1));
        assert_eq!(s.control(SUPPRESS, 5001, 0), Some(0));
        assert_eq!(s.end(STATE, 2, c), Some(1));
    }
    #[test]
    fn no_stale_position_can_enable_suppression() {
        let mut s = Envelope::default();
        assert_eq!(s.begin(POSITION, 0, 0, 16001), Some(1));
        assert_eq!(s.commit(0, b"", 16001), Some(1));
        assert_eq!(s.apply(EXISTS, 16001, 1000), Some(LOST));
        assert_eq!(s.control(ARM, 16002, EXISTS), Some(0));
        assert_eq!(s.end(POSITION, 0, 0), Some(1));
        assert_eq!(s.begin(STATE, 16385, 0, 16005), None);
    }
    #[test]
    fn restored_generation_is_used_before_the_next_measured_position() {
        let mut route = Route::default();
        route.apply(NEW_EPOCH, 1000, 17);
        route.apply(NEXT_STEP, 1200, 18);
        route.renamed = true;
        route.saved_step = route.step;
        route.step = 1;
        route.apply(FIX, 1500, 18);
        assert_eq!((route.epoch, route.generation, route.step), (17, 2, 2));
        assert_eq!(route.snapshot(16500), 3);
        assert_eq!(route.snapshot(16501), 0);
        route.apply(SAME_STEP, 16502, 18);
        assert_eq!(route.snapshot(16502), 1);
        route.apply(NEW_EPOCH, 16503, 18);
        assert_eq!(
            (route.epoch, route.generation, route.step, route.position_at),
            (18, 1, 1, 0)
        );
    }
    #[test]
    fn only_an_expired_held_packet_can_be_replaced_without_end() {
        let mut s = Envelope::default();
        s.begin(STATE, 2, 1, 1000);
        assert_eq!(s.begin(STATE, 1, 1, 3001), None);
        s.control(HOLD, 3000, 0);
        assert_eq!(s.begin(STATE, 1, 1, 3000), None);
        assert_eq!(s.begin(STATE, 1, 1, 3001), Some(1));
        assert_eq!(s.chunk(1, &[48, 48], &mut [0; 1]), None);
    }
}
