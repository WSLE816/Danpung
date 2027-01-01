// SPDX-License-Identifier: GPL-3.0-or-later
//! Fixed field names for PP and DiPO. The only caller data are integers.
//! A short buffer or a schema mismatch discards the whole line.
pub(super) fn scalar(op: i32, a: i32, b: i32, value: i64) -> i32 {
    match op {
        // Bounds at the point where a 64-bit clock becomes a property field.
        662 if a <= b => value.max(i64::from(a)).min(i64::from(b)) as i32,
        663 if matches!(a, 999_999 | 99_999_999) => {
            if (1..i64::from(a)).contains(&value) { value.wrapping_add(1) as i32 } else { 1 }
        }
        // Missing retains the default. Only the exact property "0" opts out.
        664 => i32::from(!(a == 1 && b == i32::from(b'0'))),
        665 => value.saturating_add(1).clamp(0, 9_999) as i32,
        _ => -1,
    }
}

// One diagnostic per (connection generation, disposition). No peer or
// external text enters the native record. Zero means registration failed.
pub(super) fn quiet(reason: i32, generation: i64, data: &mut [i32]) -> Option<i64> {
    use d_kitkat_rt::numeric_line::Line;
    let [lo, hi, previous, out @ ..] = data else { return None };
    if !(0..=24).contains(&reason) || out.len() != 24 { return None; }
    let id = reason.saturating_add(1);
    let upper = (generation >> 32) as i32;
    if *lo == generation as i32 && *hi == upper && *previous == id {
        return Some(0);
    }
    let mut buf = [0; 24];
    let mut line = Line(&mut buf,0);
    if reason == 0 {
        line.add(b"run silent register")?;
    } else {
        line.add(b"publish silent ")?;
        line.num(reason)?;
    }
    for (slot, &byte) in out.iter_mut().zip(line.0.iter()) { *slot = i32::from(byte); }
    *lo = generation as i32;
    *hi = upper;
    *previous = id;
    Some(line.1 as i64)
}

#[cfg(test)]
#[test]
fn quiet_records_compare_both_halves_and_reject_unmapped_reasons() {
    let mut row=[0;27];
    for code in 0..=24 {
        let mut expected = b"run silent register".to_vec();
        if code > 0 { expected = std::format!("publish silent {code}").into_bytes(); }
        let n = expected.len();
        for gen in [1,1_i64 << 33 | 1] {
            assert_eq!(quiet(code,gen,&mut row),Some(n as i64));
            assert!(expected.iter().zip(&row[3..]).all(|(a,b)|i32::from(*a)==*b));
            assert_eq!(quiet(code,gen,&mut row),Some(0));
        }
    }
    assert_eq!(quiet(25,2,&mut row),None);
}

fn schema(topic: i32) -> Option<&'static [u8]> {
    Some(match topic {
        1 => b"switchdiag v=1|seq event gen target phase status attempt confirmed queued result",
        2 => b"connend v=1|seq type status held eu ask by age",
        3 => b"connbt v=1|seq gen acl uuid hfp1 hfp2 rf",
        4 => b"connattach v=1|seq gen op result why ms end go spp s2",
        5 => b"connstatus v=1|seq status type transfer caller",
        6 => b"connselect v=1|seq sw reason ttype ttransfer ptype ptransfer status",
        7 => b"ppdev v=1|seq line no cur",
        8 => b"conncancel v=1|seq sw cause value",
        9 => b"conntable v=1|seq op type status live mask oem gpm why match",
        10 => b"switchother v=1|seq sw op type mask why",
        11 => b"ppstate v=1|src seq lost sec ms ev sel gen target phase confirmed queued other spp cp cps aa aas same",
        12 => b"routesub v=1|gen op ok",
        13 => b"callsub v=1|seq op gen try cs cu",
        14 => b"nowsub v=1|seq op gen try np fin",
        15 => b"callkey v=2|seq down wl stat scr call cpc speech bt lp rv open",
        16 => b"callstock v=1|seq act lng can wl stat scr cpc bt lp rv tmu br",
        17 => b"cpstop v=2|seq op gen sgen try ret ctl cev cage comp live age stop why",
        18 => b"cpdim v=1|seq src dim illum raw pol set eff skip",
        19 => b"cptheme_neg v=1|seq prof sess gate rx4300 req_tags tx4301 asset setup_of setup_en",
        20 => b"builtin-ap v=1 fix=0|step restart",
        21 => b"builtin-ap v=1 fix=1|restart vendor mode on live",
        22 => b"builtin-ap v=1 fix=2|vendor mode on live tries",
        23 => b"aaplay v=1|gen try res step ms wl guard focus held play",
        24 => b"aaaudio v=1|seq ch mode frames aac buf",
        25 => b"media v=2|src raw_src changed active state has_pos dur_ok key_ms kind why input auto keys titles dir phone_titles",
        36 => b"aaver v=1|seq ev compat state why",
        41 => b"cpsessx v=1|seq n okn ce",
        26 => b"media v=3|src hook changed active state kind rule why input auto tlen pos_ms dur_ms rem_ms rst_ms key_ms touch_ms keys titles dir",
        _ => return None,
    })
}

fn bound(fields: &mut [i32], limits: &[(i32, i32)]) {
    for (v, &(lo, hi)) in fields.iter_mut().zip(limits) {
        *v = (*v).max(lo).min(hi);
    }
}

// ARMv7 must not pull a 64-bit division runtime into the Android DSO.
// Divide one 16-bit limb at a time. A remainder is always below 1000.
fn split_milli(value:u64) -> (u64,i32) {
    let mut quotient=0_u64;
    let mut remainder=0_u32;
    for shift in [48,32,16,0] {
        let chunk = (remainder << 16) | ((value >> shift) as u16 as u32);
        quotient=(quotient << 16) | u64::from(chunk/1000);
        remainder=chunk%1000;
    }
    (quotient,remainder as i32)
}

fn normalize(topic: i32, fields: &mut [i32]) {
    match (topic, fields) {
        (1, [_, _, _, _, _, status, ..]) if !(0..=4).contains(status) => *status = -1,
        (2, [_, kind, status, held, why, ask, by, _]) => {
            *kind = (*kind).clamp(-1, 255);
            *status = (*status).clamp(0, 4);
            *why = (*why).clamp(-1, 9);
            *by = i32::from(*held == 1 && (0..=8000).contains(ask))
                | (i32::from(matches!(*why, 1 | 2)) << 1);
        }
        (3, [_, gen, ..]) => *gen = (*gen).clamp(0, 99_999_999),
        (4, [_, gen, _, _, why, ..]) => {
            *gen = (*gen).clamp(0, 99_999_999);
            *why = (*why).clamp(0, 15);
        }
        (5, [_, values @ ..]) => bound(values, &[(-1,15),(-1,255),(-1,255),(0,5)]),
        (6, [_, _, _, values @ ..]) => bound(values, &[(-1,255),(-1,255),(-1,255),(-1,255),(-1,15)]),
        (8, [_, _, _, value]) => *value = (*value).clamp(-1, 255),
        (9, [_, _, values @ ..]) => bound(
            values,
            &[
                (-1, 2),
                (-1, 15),
                (-1, 1),
                (-1, 15),
                (-1, 15),
                (-1, 255),
                (0, 16),
                (-1, 1),
            ],
        ),
        (10, [_, _, _, values @ ..]) => bound(values, &[(-1, 2), (-1, 15), (0, 15)]),
        (11, [_, _, _, hi, lo, ..]) => {
            let ns = (i64::from(*hi) << 32) | i64::from(*lo as u32);
            let (us, _) = split_milli(ns.max(0) as u64);
            let (ms, _) = split_milli(us);
            let (seconds, fraction) = split_milli(ms);
            *hi = seconds.min(i32::MAX as u64) as i32;
            *lo = fraction;
        }
        (16, [_, action, ..]) => *action = (*action).clamp(-1, 99),
        (17, [_, _, _, _, _, result, ..]) => *result = (*result).clamp(-1, 20),
        (18, [_, values @ ..]) => {
            bound(
                values,
                &[(1, 4), (-1, 255), (-1, 1), (-1, 1), (0, 2), (0, 2), (-1, 1)],
            );
            if let Some(skip) = values.last_mut() {
                *skip = i32::from(*skip != 0);
            }
        }
        (24, [_, channel, mode, frames, aac, _]) => {
            *aac = i32::from(matches!(*channel, 20 | 21));
            *channel = (*channel).clamp(0, 99);
            *mode = (*mode).clamp(0, 9);
            *frames = (*frames).clamp(1, 99);
        }
        (36, [_, _, _, state, why]) => {
            if !(0..=4).contains(state) { *state = -1; }
            if !(0..=7).contains(why) { *why = 0; }
        }
        (25, v) => bound(
            v,
            &[
                (1, 2),
                (-1, 2),
                (0, 1),
                (0, 1),
                (-1, 4),
                (0, 1),
                (0, 1),
                (-1, 99999),
                (0, 4),
                (0, 18),
                (0, 1),
                (0, 1),
                (0, 999999),
                (0, 999999),
                (0, 2),
                (0, 999999),
            ],
        ),
        (26, v) => bound(
            v,
            &[
                (1, 2),
                (1, 4),
                (0, 1),
                (0, 1),
                (-1, 4),
                (0, 4),
                (0, 15),
                (0, 24),
                (0, 1),
                (0, 1),
                (0, 512),
                (-1, 86400000),
                (-1, 86400000),
                (-999999, 86400000),
                (-1, 999999),
                (-1, 99999),
                (-1, 99999),
                (0, 999999),
                (0, 999999),
                (0, 2),
            ],
        ),
        _ => {}
    }
}

// Avoid folding the entire handler into the ARMv7 JNI dispatcher.
#[inline(never)]
pub(super) fn render(topic: i32, count: i32, data: &mut [i32]) -> Option<i64> {
    let (values, out) = data.split_at_mut_checked(usize::try_from(count).ok()?)?;
    if matches!(topic, 27..=29 | 32..=35 | 37..=40 | 42) {
        use d_kitkat_rt::numeric_line::Line;
        let mut buf=[0;112];
        let mut line=Line(&mut buf,0);
        match (topic,&*values) {
            (34,[seq,hi,lo,selection,sh,sl,kind]) => {
                let pair = |h:i32,l:i32| (i64::from(h)<<32)|i64::from(l as u32);
                line.add(b"v2")?;
                for value in [i64::from(*seq),pair(*hi,*lo).max(0),i64::from(*selection),
                    pair(*sh,*sl),i64::from(*kind)] {
                    line.add(b";")?;
                    line.long(value)?;
                }
            }
            (35,[state,hi,lo]) if (0..=255).contains(state) => {
                line.add(b"1;")?;
                line.num(*state)?;
                line.add(b";")?;
                line.long((i64::from(*hi)<<32)|i64::from(*lo as u32))?;
            }
            (32,[status,eh,el,gh,gl,xh,xl]) => {
                line.add(b"1;")?;
                line.num(*status)?;
                for (hi,lo) in [(*eh,*el),(*gh,*gl),(*xh,*xl)] {
                    line.add(b";")?;
                    line.long((i64::from(hi)<<32)|i64::from(lo as u32))?;
                }
            }
            (33,[pid,policy,mode,setting]) => {
                line.add(b"3")?;
                for v in [*pid,*mode,*setting,*policy] {
                    line.add(b" ")?;
                    line.num(v)?;
                }
                line.add(b"\n")?;
            }
            (42,[seq,ui,map,pref]) if (1..=99_999_999).contains(seq) => {
                line.field(b"cpuisync v=1 seq=",*seq)?;
                line.field(b" cmd=19 ui=",*ui)?;
                line.field(b" map=",*map)?;
                if *pref>=0 { line.field(b" pref=",*pref)?; }
            }
            (40,[stage,step,target,hi,lo,flags]) if (1..=5).contains(stage) && (0..=3).contains(flags) => {
                line.field(b"cparrival v=1 stage=",*stage)?;
                line.field(b" step=",*step)?;
                line.field(b" target=",*target)?;
                line.add(b" age=")?;
                line.long((i64::from(*hi)<<32)|i64::from(*lo as u32))?;
                line.field(b" disabled=",*flags&1)?;
                line.field(b" cleared=",*flags>>1)?;
            }
            (39,v) => super::map_relay::trace(&mut line,v)?,
            (37,v) => super::cp_guard::trace(&mut line,v)?,
            (38,v) => super::wireless_cp::report(&mut line,v)?,
            (27,[reason]) => super::cp_guard::describe(*reason,&mut line)?,
            (28,[3]) => line.add(b"enabled")?,
            (28,[4]) => line.add(b"expired")?,
            (28,[5]) => line.add(b"file_error")?,
            (29,[policy,night,effective,setting,pushes]) => {
                line.add(b"v1")?;
                for v in [*policy,*night,*effective,*setting,(*pushes).clamp(0,9999)] {
                    line.add(b";")?;
                    line.num(v)?;
                }
            }
            _ => return None,
        }
        for (slot, &byte) in out.get_mut(..line.1)?.iter_mut().zip(line.0.iter()) {
            *slot=i32::from(byte);
        }
        return Some(line.1 as i64);
    }
    if topic == 36 && !matches!(&*values, [1..=99_999_999, 1..=6, 0 | 1, _, _]) {
        return None;
    }
    let mut buf = [0; 256];
    let mut line = d_kitkat_rt::numeric_line::Line(&mut buf, 0);
    fields(&mut line, topic, values)?;
    for (slot, &byte) in out.get_mut(..line.1)?.iter_mut().zip(line.0.iter()) {
        *slot = i32::from(byte);
    }
    Some(line.1 as i64)
}

#[inline(never)]
pub(super) fn fields(
    line: &mut d_kitkat_rt::numeric_line::Line<'_>, topic: i32, values: &mut [i32],
) -> Option<()> {
    let mut parts = schema(topic)?.split(|&c| c == b'|');
    line.add(parts.next()?)?;
    let mut keys = parts.next()?.split(|&c| c == b' ');
    normalize(topic, values);
    for &v in values.iter() {
        line.add(b" ")?;
        line.add(keys.next()?)?;
        line.field(b"=", v)?;
    }
    keys.next().is_none().then_some(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn sync_short_and_long_rows_are_compatible() {
        for pref in [-2,-1,0,1,2,9,99] {
            let mut row=[0;256];
            row[..4].copy_from_slice(&[17,-1,2,pref]);
            let n=render(42,4,&mut row).unwrap() as usize;
            let bytes: std::vec::Vec<_>=row[4..4+n].iter().map(|&v|v as u8).collect();
            let mut expected=std::string::String::from("cpuisync v=1 seq=17 cmd=19 ui=-1 map=2");
            if pref>=0 {expected.push_str(&std::format!(" pref={pref}"));}
            assert_eq!(bytes,expected.as_bytes());
        }
    }
    #[test]
    fn arrival_diagnostics_keep_the_two_status_bits_separate() {
        for flags in 0..=3 {
            let mut row=[0;256];
            row[..6].copy_from_slice(&[2,19,25,1,-1,flags]);
            let n=render(40,6,&mut row).unwrap() as usize;
            let wire:std::vec::Vec<_>=row[6..6+n].iter().map(|c|*c as u8).collect();
            let expected=std::format!("cparrival v=1 stage=2 step=19 target=25 age=8589934591 disabled={} cleared={}", flags&1,flags>>1);
            assert_eq!(wire,expected.as_bytes());
        }
        assert_eq!(render(40,6,&mut [0;256]),None);
    }

    #[test]
    fn pp_callback_clock_is_a_single_monotonic_sample() {
        for ns in [-1,0,1_999_999,9_009_999_000,1_i64<<40,i64::MAX].into_iter().chain(
            (0..=65_535_i64).map(|n| n.wrapping_mul(53_928_893_341_482_177))) {
            let mut row = [0,1,0,(ns>>32) as i32,ns as i32];
            normalize(11,&mut row);
            assert_eq!(row[3],(ns.max(0)/1_000_000_000).min(i32::MAX.into()) as i32);
            assert_eq!(row[4],(ns.max(0)/1_000_000%1000) as i32);
        }
    }

    #[test]
    fn version_trace_is_numeric_and_bounded() {
        let mut row = [0; 96];
        row[..5].copy_from_slice(&[2, 6, 0, 8, -2]);
        let n = render(36, 5, &mut row).unwrap() as usize;
        let line: std::vec::Vec<_> = row[5..5+n].iter().map(|v| *v as u8).collect();
        assert_eq!(line, b"aaver v=1 seq=2 ev=6 compat=0 state=-1 why=0");
        row[1] = 7;
        assert_eq!(render(36, 5, &mut row), None);
    }

    #[test]
    fn pp_property_clocks_retain_both_limbs() {
        let mut data = [0;256];
        data[..7].copy_from_slice(&[6,1,-1,5,1,0,2]);
        let n=render(34,7,&mut data).unwrap() as usize;
        let line:std::vec::Vec<_>=data[7..7+n].iter().map(|v|*v as u8).collect();
        assert_eq!(line,b"v2;6;8589934591;5;4294967296;2");
        data[..3].copy_from_slice(&[255,0,-1]);
        let n=render(35,3,&mut data).unwrap() as usize;
        let line:std::vec::Vec<_>=data[3..3+n].iter().map(|v|*v as u8).collect();
        assert_eq!(line,b"1;255;4294967295");
        data[0]=-1;
        assert_eq!(render(35,3,&mut data),None);
    }
    #[test]
    fn guard_window_and_appearance_use_the_live_policy() {
        let mut data=[0;128];
        data[0]=4;
        let n=render(27,1,&mut data).unwrap();
        let bytes:std::vec::Vec<_>=data[1..=n as usize].iter().map(|&i|i as u8).collect();
        assert_eq!(bytes,b"crash guard (2 starts in 10 min, cleared after a 60 s CarPlay session)");
        assert_eq!(render(28,1,&mut data),Some(7));
        data[..5].copy_from_slice(&[1,0,1,-1,10000]);
        let n=render(29,5,&mut data).unwrap();
        let bytes:std::vec::Vec<_>=data[5..5+n as usize].iter().map(|&i|i as u8).collect();
        assert_eq!(bytes,b"v1;1;0;1;-1;9999");
        assert!(render(29,4,&mut data).is_none());
    }

    #[test]
    fn diagnostics_never_roll_over_into_a_negative_age_or_unsolicited_opt_out() {
        for ceiling in [999_999,99_999_999] {
            assert_eq!(scalar(663,ceiling,0,i64::from(ceiling)-1),ceiling);
            for value in [-1,0,i64::from(ceiling),i64::MAX] {
                assert_eq!(scalar(663,ceiling,0,value),1);
            }
        }
        assert_eq!(scalar(662,-1,255,i64::MIN),-1);
        assert_eq!(scalar(662,-1,255,i64::MAX),255);
        assert_eq!(scalar(665,0,0,i64::MAX),9999);
        assert_eq!(scalar(664,1,48,0),0);
        for (length,first) in [(0,0),(-1,0),(2,48),(1,49)] {
            assert_eq!(scalar(664,length,first,0),1);
        }
    }

    #[test]
    fn longest_media_row_is_bounded_and_free_of_string_inputs() {
        let mut row = [i32::MAX; 256];
        row[4] = i32::MIN;
        let n = render(26, 20, &mut row).unwrap();
        let bytes: std::vec::Vec<_> = row[20..20 + n as usize].iter().map(|&v| v as u8).collect();
        assert_eq!(bytes, b"media v=3 src=2 hook=4 changed=1 active=1 state=-1 kind=4 rule=15 why=24 input=1 auto=1 tlen=512 pos_ms=86400000 dur_ms=86400000 rem_ms=86400000 rst_ms=999999 key_ms=99999 touch_ms=99999 keys=999999 titles=999999 dir=2");
        assert!(render(25, 16, &mut row).is_some());
        assert!(render(26, 19, &mut row).is_none());
    }
    #[test]
    fn fixed_fields_and_length_are_enforced() {
        let mut row = [0; 256];
        row[..9].copy_from_slice(&[1, 9, 999, -8, 2, 9, -3, 4, 2]);
        let n = render(18, 9, &mut row).unwrap();
        let bytes: std::vec::Vec<_> = row[9..9 + n as usize].iter().map(|v| *v as u8).collect();
        assert_eq!(
            bytes,
            b"cpdim v=1 seq=1 src=4 dim=255 illum=-1 raw=1 pol=2 set=0 eff=1 skip=1"
        );
        assert_eq!(render(18, 8, &mut row), None);
        assert_eq!(render(18, 9, &mut [0; 12]), None);
        assert_eq!(render(23, 0, &mut row), None);
        for (index, n) in [
            10, 8, 7, 10, 5, 8, 4, 4, 10, 6, 19, 3, 6, 6, 12, 13, 14, 9, 10, 2, 5, 5,
        ]
        .iter()
        .enumerate()
        {
            assert!(render(index as i32 + 1, *n, &mut row).is_some());
        }
    }
}
