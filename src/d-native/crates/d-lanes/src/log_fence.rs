// SPDX-License-Identifier: GPL-3.0-or-later
//! Per-app log collector fences and writer gates. Java owns the locks,
//! filesystem, SystemProperties and FileObserver. Only a successful close
//! advances the writer count. A fence must never acknowledge a failed write.
mod capture;
pub(super) use capture::native_capture;
use d_kitkat_rt::{digits::unsigned, log_level, numeric_line::Line, words::Record};

// Only these three processes write the logs consumed at the file fence.
// The Android process reads its own procfs files. Return byte offsets into
// those exact buffers, never an arbitrary name to use as an app directory.
pub(super) fn writer(kind: i32, data: &[u8]) -> Option<i32> {
    if kind == 1 {
        let name = data.split(|&c| c == 0 || c == b':').next()?;
        // libDLanes is freestanding. Slice equality on the Android target
        // may otherwise turn these constants into a libc memcmp reference.
        let expected: &[u8] = match name.len() {
            34 => b"com.google.android.projection.sink",
            19 => b"com.daudio.app.dipo",
            15 => b"com.mnsoft.navi",
            _ => return None,
        };
        return name
            .iter()
            .zip(expected)
            .all(|(a, b)| a == b)
            .then_some(name.len() as i32);
    }
    if kind != 2 || data.len() > 1024 {
        return None;
    }
    let (pid, rest) = data.split_at_checked(data.iter().position(|&c| c == b' ')?)?;
    let [b' ', b'(', name @ ..] = rest else {
        return None;
    };
    if !matches!(pid.first(), Some(b'1'..=b'9'))
        || pid.len() > 10
        || !pid.iter().all(u8::is_ascii_digit)
    {
        return None;
    }
    // comm can itself contain a space and ')'. starttime is field 22,
    // counting pid, comm and state as fields 1, 2 and 3.
    let mut field = name
        .get(
            name.windows(2)
                .rposition(|w| matches!(w, [b')', b' ']))?
                .checked_add(2)?..,
        )?
        .trim_ascii_start();
    for _ in 0..19 {
        field = field
            .get(field.iter().position(|&b| b == b' ')?.checked_add(1)?..)?
            .trim_ascii_start();
    }
    let start = field.get(..field.iter().position(|&b| b == b' ')?)?;
    if start.is_empty() || start.len() > 20 || !start.iter().all(u8::is_ascii_digit) {
        return None;
    }
    let off = data.len().checked_sub(field.len())?;
    Some((pid.len() as i32) << 16 | ((start.len() as i32) << 10) | off as i32)
}

const ROTATE: i64 = 512 * 1024;
const CACHE: i32 = 2000;
const REPEAT: i32 = 200;

/// Per source and caller. The JVM compares the bytes and the disposition
/// label exactly. The record holds the count, mode, flush request, last
/// file error and the retry latch. An unwritten base frame cannot be
/// represented by a repeat count alone. Retry it once immediately, then
/// at the ordinary flush interval without flooding logcat or storage.
fn repeat(data: &mut [i32], mode: i64, same: i64) -> Option<i32> {
    let [count, last_mode, flush, failed, retried] = data else {
        return None;
    };
    let mode = i32::try_from(mode).ok()?;
    if !(0..REPEAT).contains(count)
        || !matches!(same, 0 | 1)
        || !matches!(*failed, 0 | 1)
        || !matches!(*retried, 0 | 1)
    {
        return None;
    }
    *flush = 0;
    if same == 0 || mode != *last_mode {
        if *failed == 0 {
            *flush = *count;
        }
        *last_mode = mode;
        *retried = 0;
        *count = 0;
        return Some(1);
    }
    *count = count.checked_add(1)?;
    if *failed == 1 && (*retried == 0 || *count == REPEAT) {
        *retried = 1;
        *count = 0;
        return Some(2);
    }
    if *count == REPEAT {
        *flush = *count;
        *count = 0;
    }
    Some(0)
}
fn epoch(text: &[i32]) -> Option<i64> {
    let mut parts = text.split(|&ch| ch == 32);
    let n = unsigned(parts.next()?)?;
    let key = parts.next()?;
    if n <= 0 || key.is_empty() || !key.iter().all(|v| (33..=126).contains(v)) {
        return None;
    }
    match parts.next()? {
        // always, manual
        [97, 108, 119, 97, 121, 115] | [109, 97, 110, 117, 97, 108] if parts.next().is_none() => {
            Some(n)
        }
        _ => None,
    }
}
fn digits(s: &[i32]) -> bool {
    matches!(s.first(), Some(49..=57)) && s.iter().all(|x| (48..=57).contains(x))
}

fn line(words: &mut [i32], gen: i64, kind: i64) -> Option<i32> {
    let (header, out) = words.split_at_mut_checked(30)?;
    let mut bytes = [0; 120];
    let mut line = Line(&mut bytes, 0);
    match kind {
        0 if gen >= 0 => {
            line.add(b"danpung-lane.log")?;
            if gen != 0 {
                line.add(b".g")?;
                line.long(gen)?;
            }
        }
        1 => {
            let mut it = header.iter();
            let count = i64::get(&mut it)?;
            if count < 0 || gen < 0 {
                return None;
            }
            line.add(b" ")?;
            line.long(count)?;
            line.add(b" ")?;
            line.long(gen)?;
            line.add(b"\n")?;
        }
        2 => {
            let &[plan, n] = header.first_chunk::<2>()?;
            line.add(b"gate=")?;
            line.add(match plan {
                -1 => b"error",
                0 | 4 => b"send",
                1 => b"skip-superseded",
                2 | 3 => b"stock-slot",
                _ => return None,
            })?;
            line.field(b" src=phone n=", n)?;
        }
        3 => {
            let &[plan, blocked] = header.first_chunk::<2>()?;
            line.add(b"src=phone act=")?;
            line.add(match plan {
                -3 | -2 => b"pass",
                _ if blocked != 0 => b"block",
                3 | 4 => b"clear",
                _ => b"pass",
            })?;
            line.add(b" k=-1 why=")?;
            line.add(match plan {
                -3 => b"error",
                -2 => b"noproj",
                1 => b"aa-stock",
                _ => b"phone",
            })?;
            line.add(b" M=- ad=-1 ep=-1/0")?;
        }
        4 => line.fields(b"rich lanes=\0 step=\0 primary=\0 lane_m=\0", header.first_chunk::<4>()?)?,
        _ => return None,
    }
    line.pack(out)
}

pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        165 => line(data, now, aux),
        216 => {
            let mut raw = [0; 64];
            let mut row = Line(&mut raw, 0);
            row.add(b" epoch=")?;
            row.long(now)?;
            row.add(b" generation=")?;
            row.long(aux)?;
            row.pack(data.get_mut(30..)?)
        }
        193 => {
            let (header, out) = data.split_at_mut_checked(30)?;
            let [seq, at, reason, ..] = header else {
                return None;
            };
            if !(1..=8).contains(&*at) || !(1..=8).contains(&*reason) {
                return None;
            }
            let mut bytes = [0u8; 80];
            let mut diag = Line(&mut bytes, 0);
            let next = diag.cp_header(now, 3)?;
            diag.fields(b" at=\0 reason=\0", &[*at, *reason])?;
            let n = diag.pack(out)?;
            *seq = next;
            Some(n)
        }
        // AA snapshots keep a pending closing session until the first
        // snapshot for the replacement is rotated. CP and AA media rings
        // instead have independent slots, even on the same writer.
        205 => match &*data {
            [1,1,0,_,_] => Some(1),
            [1,0,1,_,_] => Some(2),
            [0,1,1,0,_] => Some(2),
            [0,1,1,1,same_root] => Some(if *same_root == 1 && now==aux {2} else {3}),
            _ => None,
        },
        166 => {
            let seq = i64::get(&mut data.iter())?;
            if now == 1 {
                seq.checked_add(1)?.put(&mut data.iter_mut())?;
            }
            Some(i32::from(now == 1))
        }
        167 => Some(i32::from(
            digits(data)
                && (aux == 0 || (now > 0 && aux >= now && aux.saturating_sub(now) >= 60_000)),
        )),
        168 => {
            let (result, text) = data.split_at_mut_checked(2)?;
            let value = epoch(text).unwrap_or(0);
            value.put(&mut result.iter_mut())?;
            Some(i32::from(value > 0))
        }
        169 => {
            let [retry, observed, cached] = data else {
                return None;
            };
            Some(match (*retry, *observed, *cached) {
                (1, _, _) => 25,
                (_, 1, _) => 80,
                (_, _, 1) => 25,
                _ => 50,
            })
        }
        // A single atomic VM snapshot carries the sample tick, ttl and level.
        // A watcher can revoke a lease, never mint one or advance a file epoch.
        170 | 171 => {
            let &[key, alias, recent, stopped] = &*data else { return None; };
            let file = log_level::enabled(key, alias, recent, stopped, false);
            let metrics = log_level::enabled(key, alias, recent, stopped, true);
            let level = i32::from(file) | (i32::from(!file && metrics) << 1);
            if op == 171 {
                let parked = key == 0 && stopped == 1;
                return Some(i32::from(parked) | (i32::from((aux as i32 & 3) != level) << 1));
            }
            if !(0..=i64::MAX >> 16).contains(&now) { return None; }
            let start = file && aux & 1 == 0;
            Some(CACHE << 3 | i32::from(start) << 2 | level)
        }
        172 => Some(if aux == 1 {
            (now as i32).wrapping_add(1).rem_euclid(12)
        } else {
            0
        }),
        173 => {
            let &[head, body] = &*data else {
                return None;
            };
            if head < 0 || body < 0 || now < 0 {
                return None;
            }
            let n = now
                .saturating_add(i64::from(head))
                .saturating_add(i64::from(body));
            Some(if aux == 0 || n <= ROTATE {
                0
            } else if n <= ROTATE * 2 {
                1
            } else {
                2
            })
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn log_writer_and_starttime_require_complete_fields() {
        assert_eq!(writer(1, b"com.mnsoft.navi\0"), Some(15));
        assert_eq!(writer(1, b"com.daudio.app.dipo:publisher\0args"), Some(19));
        for app in [
            b"com.mnsoft.navi".as_slice(),
            b"com.daudio.app.dipo",
            b"com.google.android.projection.sink",
        ] {
            assert_eq!(writer(1, app), Some(app.len() as i32));
            for i in 0..app.len() {
                let mut changed = app.to_vec();
                changed[i] ^= 1;
                assert_eq!(writer(1, &changed), None);
            }
        }
        assert_eq!(writer(1, b"com.mnsoft.navi0"), None);
        assert_eq!(writer(1, b"com.tcc.iap2"), None);
        let line =
            b"123 (render ) media) S 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 653703 23 24";
        let fields = writer(2, line).unwrap();
        let i = (fields & 1023) as usize;
        assert_eq!(fields >> 16, 3);
        assert_eq!((fields >> 10) & 63, 6);
        assert_eq!(&line[i..i + 6], b"653703");
        for end in 0..i + 7 {
            assert_eq!(writer(2, &line[..end]), None);
        }
        let mut bad = *line;
        bad[i] = b'-';
        assert_eq!(writer(2, &bad), None);
    }

    use std::vec::Vec;
    #[test]
    fn only_successfully_recorded_frames_can_be_collapsed() {
        let mut r = [0; 5];
        assert_eq!(repeat(&mut r, 6, 0), Some(1));
        r[3] = 1;
        assert_eq!(repeat(&mut r, 6, 1), Some(2));
        for _ in 1..200 {
            assert_eq!(repeat(&mut r, 6, 1), Some(0));
            assert_eq!(r[2], 0);
        }
        assert_eq!(repeat(&mut r, 6, 1), Some(2));
        r[3] = 0;
        for n in 1..=201 {
            assert_eq!(repeat(&mut r, 6, 1), Some(0));
            assert_eq!(r[2], if n == 200 { 200 } else { 0 });
        }
        assert_eq!(repeat(&mut r, 7, 1), Some(1));
        assert_eq!(r[2], 1);
        assert_eq!(repeat(&mut r, 7, 0), Some(1));
        assert_eq!(r[2], 0);
        assert_eq!(repeat(&mut r[..4], 7, 1), None);
        assert_eq!(repeat(&mut r, i64::MAX, 1), None);
    }
    fn text(raw: &str) -> Vec<i32> {
        raw.encode_utf16().map(i32::from).collect()
    }
    #[test]
    fn only_live_writer_requests_and_decimal_pids() {
        for bad in [
            "",
            "0 a manual",
            "-1 a always",
            "+4 a manual",
            "4  manual",
            "0x4 a manual",
            "4 a manual x",
            "4 a manual ",
            "4 a auto",
            "４ x manual",
            "9223372036854775808 p always",
        ] {
            assert_eq!(epoch(&text(bad)), None, "{bad}");
        }
        assert_eq!(
            epoch(&text("9223372036854775807 42-312-111 always")),
            Some(i64::MAX)
        );
        for p in ["", "0", "01", "1.2", "-9", "1/2", "１"] {
            assert!(!digits(&text(p)));
        }
        assert_eq!(dispatch(167, &mut text("17"), 1, 60000), Some(0));
        assert_eq!(dispatch(167, &mut text("17"), 1, 60001), Some(1));
    }
    #[test]
    fn acknowledgements_and_rotation_are_commit_based() {
        let mut data = [0; 128];
        for (ok, seq) in [(1, 1), (0, 1), (1, 2)] {
            assert_eq!(dispatch(166, &mut data, ok, 0), Some(ok as i32));
            assert_eq!(data[0], seq);
        }
        let mut name = |value, mode| {
            let n = dispatch(165, &mut data, value, mode).unwrap();
            std::string::String::from_utf8(
                data[30..]
                    .iter()
                    .copied()
                    .flat_map(i32::to_le_bytes)
                    .take(n as usize)
                    .collect(),
            )
            .unwrap()
        };
        assert_eq!(name(0, 0), "danpung-lane.log");
        assert_eq!(name(4294967296, 0), "danpung-lane.log.g4294967296");
        assert_eq!(name(3, 1), " 2 3\n");
        for (len, expect) in [
            (ROTATE - 1, 0),
            (ROTATE, 1),
            (ROTATE * 2 - 1, 1),
            (ROTATE * 2, 2),
            (i64::MAX, 2),
        ] {
            assert_eq!(dispatch(173, &mut [0, 1], len, 1), Some(expect));
        }
        let mut row = [0, 1, 1, 0];
        assert_eq!(dispatch(170, &mut row, 0, 0), Some(CACHE << 3 | 2));
    }

    #[test]
    fn watcher_revokes_or_refreshes_both_levels_without_starting_a_writer() {
        for key in -1..=2 {
            for mask in 0..32 {
                let [alias,recent,stop] = [mask&1,(mask>>1)&1,(mask>>2)&1];
                let old = mask>>3;
                let mut row=[key,alias,recent,stop];
                let detailed = key==1 || key<0 && alias==1;
                let level = if detailed {1} else if recent==1 && stop==0 {2} else {0};
                let previous = 1234i64<<16 | i64::from(old);
                let decision=dispatch(170,&mut row,1234,previous).unwrap();
                assert_eq!(decision&3,level);
                assert_eq!(decision>>3,CACHE);
                assert_eq!(decision&4!=0,detailed && old&1==0);
                assert_eq!(dispatch(171,&mut row,0,previous), Some(
                    i32::from(key==0 && stop==1) | (i32::from(old!=level)<<1)));
                assert_eq!(dispatch(170,&mut row,-1,previous),None);
                assert_eq!(dispatch(170,&mut row,i64::MAX,previous),None);
            }
        }
    }
}

#[cfg(test)]
#[test]
fn pending_snapshots_do_not_mix_callers_roots_or_sessions(){
    for previous in [0,1] {
        for root in [0,1] {
            for epoch in [-5,1,2] {
                let mut state=[0,1,1,previous,root];
                let shift=previous==1 && (root!=1||epoch!=1);
                assert_eq!(dispatch(205,&mut state,1,epoch),Some(if shift{3}else{2}));
                for (a,b,slot) in [(1,0,Some(1)),(0,1,Some(2)),(1,1,None),(0,0,None)] {
                    assert_eq!(dispatch(205,&mut [1,a,b,previous,root],1,epoch),slot);
                }
            }
        }
    }
}
