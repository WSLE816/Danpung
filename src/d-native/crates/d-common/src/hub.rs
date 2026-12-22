// SPDX-License-Identifier: GPL-3.0-or-later
//! Anonymous complete snapshots. All devices use little endian ARMv7.
pub const NAME: &[u8; 14] = b"danpung.hub.v1";
pub const KEY: &str = "sys.danpung.hub";
pub const MAGIC: u32 = u32::from_le_bytes(*b"DWH1");
pub const SIZE: usize = 32;
pub const AGE_MS: u32 = 2_000;
pub const INTENT_MS: u32 = 10_000;

/// CLOCK_BOOTTIME includes suspend on both the PP sender and DCore.
/// Bionic API 19 and the unversioned clock_gettime entry point in the
/// static armv7-musl runtime use two C longs (clock_gettime32 on ARM).
#[cfg(any(target_os = "android", target_os = "linux"))]
pub fn boot_ms() -> Option<u32> {
    use core::ffi::c_long;
    extern "C" {
        fn clock_gettime(clock: i32, t: *mut c_long) -> i32;
    }
    let mut t = [0 as c_long; 2];
    // SAFETY: t is a writable, aligned timespec for the above ABIs.
    if unsafe { clock_gettime(7, t.as_mut_ptr()) } != 0 {
        return None;
    }
    let [seconds, nanos] = t;
    if seconds < 0 || !(0..1_000_000_000).contains(&nanos) {
        return None;
    }
    Some(
        (seconds as u32)
            .wrapping_mul(1_000)
            .wrapping_add(nanos as u32 / 1_000_000),
    )
}

/// Per-boot ACC counter. Only the PP power observer advances it.
pub fn cycle_value(input: &[u8]) -> Option<i32> {
    if input.is_empty() || input.len() > 8 {
        return None;
    }
    input.iter().try_fold(0i32, |value, &digit| {
        if !digit.is_ascii_digit() {
            return None;
        }
        value
            .checked_mul(10)?
            .checked_add(i32::from(digit.wrapping_sub(b'0')))
    })
}

/// The order is PP (1 CP, 2 AA), independent of the climate/TBT caller enum.
#[derive(Default, Clone, Copy, Debug, PartialEq, Eq)]
pub struct Grant {
    pub epoch: u32,
    pub selection: u32,
    pub aa: u32,
    pub cp: u32,
    pub target: u32,
    pub until: u32,
}
impl Grant {
    pub fn parse(bytes: &[u8]) -> Option<Self> {
        let mut fields = bytes.strip_prefix(b"1;")?.split(|&b| b == b';');
        let mut word = || {
            let token = fields.next()?;
            if token.is_empty() || token.len() > 10 {
                return None;
            }
            token.iter().try_fold(0u32, |v, &digit| {
                if !digit.is_ascii_digit() {
                    return None;
                }
                v.checked_mul(10)?
                    .checked_add(u32::from(digit.wrapping_sub(b'0')))
            })
        };
        let grant = Self {
            epoch: word()?,
            selection: word()?,
            aa: word()?,
            cp: word()?,
            target: word()?,
            until: word()?,
        };
        if fields.next().is_some() || grant.epoch == 0 || grant.target > 2 {
            None
        } else {
            Some(grant)
        }
    }

    pub fn permits(self, protocol: u32, now: u32) -> bool {
        let remaining = self.until.wrapping_sub(now);
        self.target == 0 || self.target == protocol || !(1..=INTENT_MS).contains(&remaining)
    }
}

/// No addresses, strings, opaque pointers or raw payloads in the wire format.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Event {
    pub epoch: u32,
    pub source: u32,
    pub seq: u32,
    pub flags: u32,
    pub ms: u32,
    pub generation: u64,
}

/// Low byte identifies the table. Code 255 is reserved for a complete
/// eleven-role binding (proof 5). Older builds can report proof 4 alongside
/// a known layout when only their four status readers were rebound.
pub fn phone_layout(flags: u32) -> bool {
    matches!((flags >> 8, flags & 255), (0..=2 | 4, 39 | 40 | 139 | 140 | 240) | (3, 39) | (5, 255))
}

/// Only fixed masks. The receiver never treats an observation as control authority.
pub fn climate_report(source: u32, flags: u32, packed: u64) -> bool {
    let allowed = match source {
        // AA packs the vent selector into bits 18..25. MAX A/C is pair 21
        // in the two reports, but uses bit 26 in the declaration.
        13 if flags & !0x47ff_ffff == 0 => (flags & 0x3_ffff) | ((flags >> 5) & (1 << 21)),
        14 if flags < (1 << 22) => flags,
        _ => return false,
    };
    let bits = u64::from(allowed);
    packed & !(bits | (bits << 22)) == 0
}

impl Event {
    pub fn valid(self) -> bool {
        match self.source {
            1 => self.flags < 128 && self.flags & 3 != 3,
            2 | 3 => self.flags < 128 && self.flags & 48 != 48,
            4..=7 => self.flags <= 4,
            8 => self.flags <= 1,
            9 => self.flags < 32,
            // Owner of the PhoneProjection selector only. No generation,
            // address, member name or selector output can change a grant.
            10 => self.generation == 0 && phone_layout(self.flags),
            // Observation-only. 1 is transport evidence before a session.
            11 | 12 if self.flags == 1 => self.generation == 0,
            11 | 12 if (2..=13).contains(&self.flags) => true,
            11 => self.flags & 128 != 0 && self.flags < 1024,
            13 | 14 => climate_report(self.source, self.flags, self.generation),
            _ => false,
        }
    }
    pub fn words(self) -> [u32; 8] {
        [
            MAGIC,
            self.epoch,
            self.source,
            self.seq,
            self.flags,
            self.ms,
            self.generation as u32,
            (self.generation >> 32) as u32,
        ]
    }
    pub fn read(bytes: &[u8; SIZE]) -> Option<Self> {
        let [magic, epoch, source, seq, flags, ms, lo, hi] = bytes
            .as_chunks::<4>()
            .0
            .first_chunk::<8>()?
            .map(u32::from_le_bytes);
        let e = Self {
            epoch,
            source,
            seq,
            flags,
            ms,
            generation: u64::from(lo) | (u64::from(hi) << 32),
        };
        (magic == MAGIC && e.valid()).then_some(e)
    }
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub fn send_snapshot(words: &[u32; 8]) -> bool {
    #[repr(C)]
    struct Address {
        family: u16,
        zero: u8,
        name: [u8; NAME.len()],
    }
    let addr = Address {
        family: 1,
        zero: 0,
        name: *NAME,
    };
    extern "C" {
        fn socket(domain: i32, kind: i32, protocol: i32) -> i32;
        fn connect(fd: i32, addr: *const Address, len: u32) -> i32;
        fn send(fd: i32, bytes: *const u32, len: usize, flags: i32) -> isize;
        fn close(fd: i32) -> i32;
    }
    // AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC. A full backlog is a dropped event.
    // SAFETY: the abstract address length covers only initialized fields. The
    // encoded frame is a fixed word array. The fresh descriptor is closed once.
    unsafe {
        let fd = socket(1, 1 | 0o4000 | 0o2000000, 0);
        if fd < 0 {
            return false;
        }
        let ok = connect(fd, &addr, 3u32.saturating_add(NAME.len() as u32)) == 0
            && send(fd, words.as_ptr(), SIZE, 0x4040) == SIZE as isize;
        close(fd);
        ok
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn power_cycle_is_bounded() {
        for raw in [&b""[..], b"-1", b"1\n", b"2;3", b"100000000"] {
            assert_eq!(cycle_value(raw), None);
        }
        assert_eq!(cycle_value(b"0"), Some(0));
        assert_eq!(cycle_value(b"99999999"), Some(99_999_999));
    }
    #[test]
    fn invalid_never_authorizes_a_veto() -> Result<(), &'static str> {
        for bytes in [
            &b""[..],
            b"1;0;0;0;0;2;2",
            b"1;1;1;1;1;1;4294967296",
            b"1;1;1;1;1;1;2;",
            b"1;1;1;1;1;3;2",
        ] {
            assert_eq!(Grant::parse(bytes), None);
        }
        let g = Grant::parse(b"1;10;11;12;13;2;100").ok_or("valid grant rejected")?;
        assert!(!g.permits(1, 99));
        assert!(g.permits(2, 99));
        assert!(g.permits(1, 100));
        assert!(g.permits(1, 101));
        assert!(!g.permits(1, u32::MAX));
        Ok(())
    }
}
