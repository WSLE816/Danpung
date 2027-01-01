//! Verified Korean Gen5W EVs. Use only a live vehicle reading. Never keep
//! vehicle measurements on disk, fill an absent curve or guess pack size.
use crate::control::encode::Writer;
use crate::protobuf::{Reader, Wire};

pub(super) const FUEL: u8 = 1;
pub(super) const VEM: u8 = 2;
const TTL: i64 = 6000;

#[derive(Clone, Copy, PartialEq, Debug)]
pub(super) struct Sample {
    at: i64,
    pct_milli: i32,
    range_m: i32,
    capacity: i32,
}
impl Sample {
    pub const NONE: Self = Self {
        at: -1,
        pct_milli: -1,
        range_m: -1,
        capacity: -1,
    };

    pub fn read(bits: i32, km: i32, raw: i32, at: i64) -> Option<Self> {
        let pct = f32::from_bits(bits as u32);
        if at < 0 || !(0.0..=100.0).contains(&pct) {
            return None;
        }
        let capacity = if (500..=100_000).contains(&raw) {
            raw.saturating_mul(2)
        } else {
            -1
        };
        let range_m = if (0..2000).contains(&km) {
            km.saturating_mul(1000)
        } else {
            -1
        };
        Some(Self {
            at,
            pct_milli: (pct * 1000.0 + 0.5) as i32,
            range_m,
            capacity,
        })
    }

    pub fn unchanged(self, last: Self) -> bool {
        Self {
            at: last.at,
            ..self
        } == last
    }
    pub fn sent_level(self) -> i32 {
        self.pct_milli
    }
    pub fn fresh(self, now: i64) -> bool {
        self.at >= 0 && (0..=TTL).contains(&now.saturating_sub(self.at))
    }
    pub fn mask(self, now: i64) -> u8 {
        if !self.fresh(now) {
            return 0;
        }
        if self.capacity > 0 && self.level() > 0 {
            FUEL | VEM
        } else {
            FUEL
        }
    }
    fn level(self) -> i32 {
        // Split the multiplication to fit in 32 bits, including 200 kWh packs.
        let a = self.capacity / 1000;
        let b = self.capacity % 1000;
        self.pct_milli
            .saturating_mul(a)
            .saturating_add(self.pct_milli.saturating_mul(b).saturating_add(50_000) / 1000)
            / 100
    }
    pub fn summary(self, now: i64, wh: i32) -> [i32; 5] {
        if !self.fresh(now) {
            return [-1; 5];
        }
        let cap = self.capacity;
        let pct = if cap > 0 && (0..=cap).contains(&wh) {
            wh.saturating_mul(100)
                .saturating_add(cap / 2)
                .checked_div(cap)
                .unwrap_or(-1)
        } else {
            -1
        };
        [
            self.pct_milli,
            self.range_m,
            cap,
            if cap > 0 { self.level() } else { -1 },
            pct,
        ]
    }

    pub fn batch(self, now: i64, wanted: u8, out: &mut [u8]) -> Option<&[u8]> {
        if wanted == 0 || self.mask(now) & wanted != wanted {
            return None;
        }
        let mut w = Writer::new(out);
        if wanted & VEM != 0 {
            // SensorBatch.23 -> VehicleEnergyModel.1 -> Battery.3/.4 -> Quantity.1
            w.message(23, |m| {
                m.message(1, |b| {
                    b.message(4, |q| q.number(1, self.capacity))?;
                    b.message(3, |q| q.number(1, self.level()))
                })
            })?;
        }
        if wanted & FUEL != 0 {
            // Battery percent on an electric car. There is no separate
            // EV_BATTERY_LEVEL sensor here. Omit unobserved warning and range.
            w.message(6, |s| {
                if self.range_m >= 0 {
                    s.number(2, self.range_m)?;
                }
                s.number(1, self.pct_milli.saturating_add(500) / 1000)
            })?;
        }
        w.prepend(&[0x80, 3])?;
        w.finish()
    }
}

// A clock only. The OEM still owns these exact request messages observed
// during channel startup. Unknown extensions and invalid refresh periods do
// not establish activity for unsolicited data.
pub(super) fn ordinary(bytes: &[u8]) -> Option<u8> {
    match bytes {
        &[8, key @ (1 | 3 | 10 | 13 | 21), 16, 0..=3] => Some(key),
        _ => None,
    }
}

// Only the two services added by this extension. A legacy or malformed
// request is left to the original receiver, including the refresh semantics.
pub(super) fn request(bytes: &[u8]) -> Option<u8> {
    if bytes.len() > 64 {
        return None;
    }
    let mut budget = 12;
    let mut sensor = None;
    let mut r = Reader::new(bytes, &mut budget);
    while !r.buf.is_empty() {
        match r.next(6)? {
            (1, Wire::Var(n)) => {
                sensor = Some(match n {
                    6 => FUEL,
                    23 => VEM,
                    _ => return None,
                })
            }
            (2, Wire::Var(0..=0x7fff_ffff_ffff_ffff)) => {}
            (1 | 2, _) => return None,
            _ => {}
        }
    }
    sensor
}

// The OEM sensor descriptor actually observed in two vehicle
// discovery sessions. A different sensor list or fuel identity belongs to the
// original firmware. Never grow past the original size of the SDP envelope.
pub(super) const SENSOR: &[u8] = &[
    0x0a, 31, 8, 3, 0x12, 27, 10, 2, 8, 1, 10, 2, 8, 3, 10, 2, 8, 10, 10, 2, 8, 13, 10, 2, 8, 21,
    16, 128, 1, 24, 0, 32, 0,
];
const FIELDS: &[u8] = &[10, 2, 8, 6, 10, 2, 8, 23, 24, 10, 32, 4, 32, 1];
pub(super) fn advertise(buf: &mut [u8], n: usize, mask: u8) -> Option<usize> {
    let fields = if mask & VEM != 0 {
        FIELDS
    } else {
        &[10, 2, 8, 6, 24, 10, 32, 4, 32, 1]
    };
    let added = fields.len().checked_sub(4)?;
    let total = n.checked_add(added)?;
    if mask & FUEL == 0 || total > buf.len() {
        return None;
    }
    let start = super::locate(buf.get(..n)?, false)?;
    let end = start.checked_add(SENSOR.len())?;
    let old_end = end.checked_sub(4)?;
    let tail = end.checked_add(added)?;
    let service = start.checked_add(1)?;
    let list = start.checked_add(5)?;
    // locate guarantees start..end contains SENSOR and tail <= total <= capacity.
    for i in (end..n).rev() {
        let byte = *buf.get(i)?;
        *buf.get_mut(i.checked_add(added)?)? = byte;
    }
    for (dst, from) in buf.get_mut(old_end..tail)?.iter_mut().zip(fields) {
        *dst = *from;
    }
    *buf.get_mut(service)? = 31u8.checked_add(added as u8)?;
    *buf.get_mut(list)? = 27u8.checked_add(added as u8)?;
    Some(total)
}
