// SPDX-License-Identifier: GPL-3.0-or-later
//! KitKat libcore 합본 tzdata와 TZif 전이표. 시작할 때 선택한 존만 보관한다.
use std::cmp::Ordering;

const KST: i32 = 9 * 3600;

fn word(bytes: &[u8], pos: usize) -> Option<u32> {
    Some(u32::from_be_bytes(
        bytes.get(pos..)?.get(..4)?.try_into().ok()?,
    ))
}

fn lookup<'a>(bytes: &'a [u8], zone: &str) -> Option<&'a [u8]> {
    if bytes.get(..6)? != b"tzdata" || *bytes.get(11)? != 0 {
        return None;
    }
    let index = word(bytes, 12)? as usize;
    let data = word(bytes, 16)? as usize;
    let end = word(bytes, 20)? as usize;
    let rows = bytes.get(index..data)?;
    let bodies = bytes.get(data..end)?;
    let (rows, tail) = rows.as_chunks::<52>();
    if index < 24 || !tail.is_empty() {
        return None;
    }
    let (mut low, mut high) = (0, rows.len());
    while low < high {
        let mid = low + (high - low) / 2;
        let row = rows.get(mid)?;
        let name = row[..40].split(|&b| b == 0).next()?;
        match name.cmp(zone.as_bytes()) {
            Ordering::Less => low = mid + 1,
            Ordering::Greater => high = mid,
            Ordering::Equal => {
                return bodies
                    .get(word(row, 40)? as usize..)?
                    .get(..word(row, 44)? as usize)
            }
        }
    }
    None
}

struct Block<'a> {
    times: &'a [u8],
    types: &'a [u8],
    infos: &'a [u8],
    next: &'a [u8],
}

fn block(bytes: &[u8], width: usize) -> Option<Block<'_>> {
    if bytes.get(..4)? != b"TZif" {
        return None;
    }
    let count = |pos| word(bytes, pos).map(|n| n as usize);
    let times = count(32)?;
    let types = count(36)?;
    if !(1..=256).contains(&types) {
        return None;
    }
    let mut rest = bytes.get(44..)?;
    let mut take = |n| {
        let (a, b) = rest.split_at_checked(n)?;
        rest = b;
        Some(a)
    };
    let stamps = take(times.checked_mul(width)?)?;
    let indices = take(times)?;
    let infos = take(types * 6)?;
    if indices.iter().any(|&n| usize::from(n) >= types) {
        return None;
    }
    take(count(40)?)?;
    take(count(28)?.checked_mul(width + 4)?)?;
    take(count(24)?)?;
    take(count(20)?)?;
    Some(Block {
        times: stamps,
        types: indices,
        infos,
        next: rest,
    })
}

pub struct Zone {
    initial: i32,
    changes: Vec<(i64, i32)>,
}

impl Zone {
    fn decode(bytes: &[u8]) -> Option<Self> {
        let first = block(bytes, 4)?;
        let (body, width) = match *bytes.get(4)? {
            0 => (first, 4),
            b'2' | b'3' => (block(first.next, 8)?, 8),
            _ => return None,
        };
        let mut changes = Vec::with_capacity(body.types.len());
        for (time, &kind) in body.times.chunks_exact(width).zip(body.types) {
            let stamp = if width == 4 {
                i64::from(word(time, 0)? as i32)
            } else {
                i64::from_be_bytes(time.try_into().ok()?)
            };
            if changes.last().is_some_and(|&(prev, _)| prev >= stamp) {
                return None;
            }
            changes.push((stamp, word(body.infos, usize::from(kind) * 6)? as i32));
        }
        // Bionic/tzcode localtime은 첫 전이 전에는 첫 표준시(tt_isdst == 0)를
        // 사용하며 표준시가 없으면 0번 형식을 쓴다. TZif v2+ POSIX 꼬리 규칙은
        // 읽지 않는다. KitKat의 fat tzdata에는 2037년까지의 전이가 들어 있다.
        let standard = body.infos.as_chunks::<6>().0.iter().find(|info| info[4] == 0);
        Some(Self {
            initial: word(standard.map_or(body.infos, |info| &info[..]), 0)? as i32,
            changes,
        })
    }

    pub fn system() -> Self {
        let normalize = |name: String| {
            let value = name.trim_end();
            let value = value.strip_prefix(':').unwrap_or(value);
            (!value.is_empty()).then(|| value.to_owned())
        };
        let name = std::env::var("DANPUNG_TZ").ok().and_then(normalize)
            .or_else(|| crate::prop::get("persist.sys.timezone").ok().and_then(normalize))
            .or_else(|| std::env::var("TZ").ok().and_then(normalize));
        Self::load(&crate::path("/system/usr/share/zoneinfo/tzdata"), name.as_deref().unwrap_or("Asia/Seoul"))
    }

    pub fn load(file: &std::path::Path, name: &str) -> Self {
        let zone = std::fs::read(file)
            .ok()
            .and_then(|bytes| Self::decode(lookup(&bytes, name)?));
        zone.unwrap_or(Self {
            initial: KST,
            changes: Vec::new(),
        })
    }

    fn offset(&self, sec: i64) -> i32 {
        let n = self.changes.partition_point(|&(t, _)| t <= sec);
        n.checked_sub(1).and_then(|i| self.changes.get(i)).map_or(self.initial, |&(_,offset)| offset)
    }

    pub fn stamp(&self, sec: i32, ns: u32) -> (String, String) {
        let local = i64::from(sec) + i64::from(self.offset(i64::from(sec)));
        let day = local.div_euclid(86400) + 719468;
        let era_day = day.rem_euclid(146097);
        let year = (era_day - era_day / 1460 + era_day / 36524 - era_day / 146096) / 365;
        let ordinal = era_day - (365 * year + year / 4 - year / 100);
        let march_month = (5 * ordinal + 2) / 153;
        let date = ordinal - (153 * march_month + 2) / 5 + 1;
        let month = (march_month + 2) % 12 + 1;
        let clock = local.rem_euclid(86400);
        (
            format!("{month:02}-{date:02}"),
            format!(
                "{:02}:{:02}:{:02}.{:03}",
                clock / 3600,
                clock / 60 % 60,
                clock % 60,
                ns / 1_000_000
            ),
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn tzif(times: &[u32], offsets: &[(i32, u8)], kinds: &[u8]) -> Vec<u8> {
        let mut b = b"TZif".to_vec();
        b.resize(32, 0);
        for n in [times.len(), offsets.len(), 1] {
            b.extend((n as u32).to_be_bytes());
        }
        for t in times {
            b.extend(t.to_be_bytes());
        }
        b.extend(kinds);
        for &(v, dst) in offsets {
            b.extend(v.to_be_bytes());
            b.extend([dst, 0]);
        }
        b.push(0);
        b
    }
    #[test]
    fn seoul_and_new_york() {
        let seoul = tzif(&[], &[(32400, 0)], &[]);
        let ny = tzif(
            &[1710054000, 1730613600],
            &[(-14400, 1), (-18000, 0)],
            &[0, 1],
        );
        let mut db = b"tzdata2024a\0".to_vec();
        let data = 24 + 2 * 52;
        for n in [24, data, data + ny.len() + seoul.len()] {
            db.extend((n as u32).to_be_bytes());
        }
        for (name, start, len) in [
            ("America/New_York", 0, ny.len()),
            ("Asia/Seoul", ny.len(), seoul.len()),
        ] {
            let mut row = [0; 52];
            row[..name.len()].copy_from_slice(name.as_bytes());
            row[40..44].copy_from_slice(&(start as u32).to_be_bytes());
            row[44..48].copy_from_slice(&(len as u32).to_be_bytes());
            db.extend(row);
        }
        db.extend(ny);
        db.extend(seoul);
        let zone = |name| Zone::decode(lookup(&db, name).unwrap()).unwrap();
        let seoul = zone("Asia/Seoul");
        assert_eq!(seoul.stamp(0, 0).1, "09:00:00.000");
        for (t, date, clock) in [
            (1704034799, "12-31", "23:59:59.999"),
            (1704034800, "01-01", "00:00:00.999"),
            (1709132400, "02-29", "00:00:00.999"),
            (1709218800, "03-01", "00:00:00.999"),
        ] {
            assert_eq!(seoul.stamp(t, 999_999_999), (date.into(), clock.into()));
        }
        let ny = zone("America/New_York");
        assert_eq!(ny.stamp(1710053999, 0).1, "01:59:59.000");
        assert_eq!(ny.stamp(1710054000, 0).1, "03:00:00.000");
        assert_eq!(ny.stamp(1730613599, 0).1, "01:59:59.000");
        assert_eq!(ny.stamp(1730613600, 0).1, "01:00:00.000");
        let dst_only = Zone::decode(&tzif(&[], &[(-14400, 1), (7200, 1)], &[])).unwrap();
        assert_eq!(dst_only.offset(0), -14400);
        assert!(lookup(&db[..127], "Asia/Seoul").is_none());
    }
}
