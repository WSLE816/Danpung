// SPDX-License-Identifier: GPL-3.0-or-later
//! Receive the same bounded BEGIN/CHUNK/COMMIT/END envelope emitted by
//! nav.rs. A commit becomes eligible to suppress legacy callbacks only
//! after both the wire check and the semantic parser have succeeded.
use core::mem::MaybeUninit;
use d_common::{crc32, Sha256Blocks};
use d_kitkat_rt::{jni::ByteArray, record, words::Record};
const BEGIN: i32 = 0x70;
const CHUNK: i32 = 0x71;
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
const WINDOW: i64 = 2000;
const FRESH: i64 = 15_000;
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
fn decode(bytes: &mut [u8]) -> Option<usize> {
    let n = bytes.len();
    if n == 0 || n > MAX_HEX || n & 1 != 0 {
        return None;
    }
    for i in 0..n / 2 {
        let k = i.wrapping_mul(2);
        let hi = digit(*bytes.get(k)?)?;
        let lo = digit(*bytes.get(k.wrapping_add(1))?)?;
        *bytes.get_mut(i)? = (hi << 4) | lo;
    }
    Some(n / 2)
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
    fn chunk(&mut self, offset: i32, bytes: &mut [u8]) -> Option<usize> {
        if offset != self.used || offset < 0 {
            return None;
        }
        let size = decode(bytes)?;
        self.used = self.used.checked_add(size as i32)?;
        if self.used > self.length {
            return None;
        }
        Some(size)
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

// The message is owned by the Java receiver. Decode a private copy of
// its chunk before writing any bytes back. The complete body is checked
// again immediately before parsing, even with a zero-length payload.
fn chunk(s: &mut Envelope, b: &ByteArray<'_>, offset: i32) -> Option<usize> {
    let mut buf = [MaybeUninit::uninit(); MAX_HEX];
    let text = b.read_all(&mut buf).ok()?;
    let n = s.chunk(offset, text)?;
    b.write(0, text.get(..n)?).ok()?;
    Some(n)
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
    let mut route = Route::get(&mut history.iter())?;
    if op == SNAPSHOT {
        return Some(route.snapshot(now));
    }
    let [kind, length, crc, chars, flags] = *args;
    let result = match op {
        BEGIN if chars == 0 => s.begin(kind, length, crc, now)?,
        END => s.end(kind, length, crc)?,
        CHUNK if s.matches(kind, crc, now) => {
            let bytes = body?;
            if bytes.length() != chars {
                return None;
            }
            args[0] = s.used;
            args[1] = chunk(&mut s, bytes, length)? as i32;
            1
        }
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
    s.put(&mut wire.iter_mut())?;
    route.put(&mut history.iter_mut())?;
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn hex_accepts_either_case_but_never_truncates() {
        let mut input = *b"aB00E1";
        assert_eq!(decode(&mut input), Some(3));
        assert_eq!(input[0], 0xab);
        assert_eq!(input[2], 0xe1);
        assert_eq!(decode(&mut [b'0'; 513]), None);
        assert_eq!(decode(&mut [b'g', b'0']), None);
        assert_eq!(decode(&mut [b'1'; 3]), None);
        assert_eq!(decode(&mut []), None);
    }
    #[test]
    fn hold_during_a_live_packet_keeps_the_matching_end() {
        let mut s = Envelope::default();
        let c = crc32(b"AB") as i32;
        assert_eq!(s.begin(STATE, 2, c, 1000), Some(1));
        assert_eq!(s.control(HOLD, 3000, 0), Some(1));
        assert!(s.matches(STATE, c, 3000));
        assert!(!s.matches(STATE, c, 3001));
        let mut digits = *b"4142";
        assert_eq!(s.chunk(0, &mut digits), Some(2));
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
        assert_eq!(s.chunk(1, &mut [48, 48]), None);
    }
}
