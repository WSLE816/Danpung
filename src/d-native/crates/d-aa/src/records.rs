// SPDX-License-Identifier: GPL-3.0-or-later
//! Fixed numeric records for GPM. The Android side only gathers measurements
//! and forwards a line to the correct property or existing diagnostics sink.
//! No part of a record is supplied as arbitrary text by the caller.
use d_kitkat_rt::numeric_line::Line;
use d_kitkat_rt::jni::ByteArray;

fn size(v: i32) -> i32 { v.clamp(0, 9999) }
fn dpi(v: i32) -> i32 { v.clamp(0, 999) }
fn position(v: i32) -> i32 { v.clamp(-9999, 9999) }
fn metric(v: i32) -> i32 { if v > 0 { size(v) } else { -1 } }
fn measured(v: i32) -> i32 { v.clamp(-1, 9999) }

use d_kitkat_rt::numeric_fields as fields;

fn elapsed_seconds(ms: i64) -> i32 {
    // Split off the low sixteen bits. Neither part needs a 64-bit ARM divide.
    let v = ms.clamp(0, 99_999_999_999) as u64;
    let high = (v >> 16) as u32;
    let low = ((high % 1000) << 16) | (v as u32 & 0xffff);
    (((high / 1000) << 16) | (low / 1000)) as i32
}

#[inline(never)]
fn encode(op: i32, v: &[i32], dst: &mut [u8]) -> Option<usize> {
    let mut line = Line(dst, 0);
    let config;
    let sample;
    let summary;
    use super::snapshot::{INPUT, WORDS};
    let v = match (op,v.len()) {
        (218,48) => v.get(..32)?,
        (90,48) => v.get(..7)?,
        (231,48) => v.get(7..14)?,
        (96,48) => {
            let a=v.first_chunk::<15>()?;
            sample=[a[14],a[0],a[3],a[4],a[5],a[6],a[1],a[2],a[7],a[8]];
            &sample
        }
        (97,48) => {
            let a=v.first_chunk::<26>()?;
            summary=[a[15],a[16],a[17],a[19],a[18],a[20],a[21],a[23],a[22],a[24],a[1],a[2],a[25]];
            &summary
        }
        (91, WORDS) => v.get(INPUT..INPUT+9)?,
        (92,48) => {
            let &[w,h,wm,hm,_,_,d,real,flags] = v.first_chunk::<9>()?;
            config=[i32::from(flags&2!=0),w,h,d,real,wm,hm];
            &config
        }
        (93, WORDS) => {
            line.field(b"aadisp v=1 seq=", *v.get(11)?)?;
            line.add(b" ")?;
            v.get(INPUT..INPUT+13)?
        }
        (94, WORDS) => v.get(INPUT+13..INPUT+31)?,
        (95, WORDS) => v.get(INPUT..INPUT+13)?,
        _=>v,
    };
    match (op, v) {
        (235, &[event @ 1..=2]) => {
            let counts = crate::sink::counts();
            line.field(b"aasink v=1 ev=", event)?;
            line.field(b" kind=32789 ok=", (counts >> 32) as i32)?;
            line.field(b" fail=", counts as i32)?;
        }
        (232, &[link,speed,p,brake,epb,reg]) => {
            // Observation only. Do not equate P with a parking brake,
            // infer a missing brake state, or expose the actual speed.
            let flag=|v| if matches!(v,0|1) { v } else { -1 };
            line.add(b"aapark v=1")?;
            line.fields(b" link=\0 moving=\0 p=\0 brake=\0 epb=\0 reg=\0",
                &[link,speed.signum(),flag(p),flag(brake),flag(epb),flag(reg)])?;
        }
        (234, v) if v.len()==48 => {
            line.field(b"aabuf v=1 link=",*v.first()?)?;
            line.fields(b" lead_ms=\0 primed=\0 warm=\0 fail=\0 queued=\0 over=\0 badlag=\0 reset=\0 gap=\0 skew=\0 holds=\0 done=\0 abort=\0 ahead=\0 spent=\0 peak=\0",v.get(32..)?)?;
        }
        (222, v) if matches!(v.len(),35|38) => {
            let (row, more)=v.split_at_checked(35)?;
            line.add(if more.is_empty(){b"aagal v=1"}else{b"aagal v=2"})?;
            line.fields(b" link=\0 offer=\0 sub=\0 tx=\0 soc=\0 range=\0 cap=\0 wh=\0 forecasts=\0 invalid=\0 q=\0 m=\0 left=\0 eta=\0 pct=\0 dte=\0 sec=\0 min=\0 watt=\0 dwell=\0 stops=\0 charge=\0 routes=\0 bad=\0 legs=\0 steps=\0 dest=\0 nack=\0 retry=\0 radv=\0 ropen=\0 rrx=\0 rdo=\0 rok=\0 rbad=\0",row)?;
            if !more.is_empty() { line.fields(b" seed=\0 seen=\0 txsoc=\0",more)?; }
        }
        (218, v) if matches!(v.len(),24|32) => {
            let (row, measured)=v.split_at_checked(24)?;
            line.add(if measured.is_empty(){b"aaav v=1"}else{b"aaav v=2"})?;
            line.fields(b" link=\0 high=\0 ch=\0 sync=\0 limit=\0 vtc=\0 min=\0 max=\0 on=\0 gate=\0 start=\0 opt=\0 bad=\0 audio=\0 video=\0 pair=\0 paced=\0 miss=\0 skew=\0 lag=\0 wait=\0 focus=\0 hints=\0 clock=\0",row)?;
            if !measured.is_empty(){
                line.fields(b" elapsed=\0 done=\0 abort=\0 samples=\0 pre=\0 post=\0 late=\0 bound=\0",measured)?;
            }
        }
        (111, &[kind, event, lo, hi]) => {
            let ms = i64::from(hi) << 32 | i64::from(lo as u32);
            line.add(match kind {
                0 => b"aapcm",
                1 if ms >= 100 => b"aafocus",
                2 if ms >= 100 => b"aapriority",
                _ => return None,
            })?;
            let code = if (1..=4).contains(&event) { event } else { 0 };
            fields!(line, " v=1 ev=" => code, " ms=" => ms.clamp(0, 99999) as i32);
        }
        (90 | 231, &[seq, n, min_x, max_x, min_y, max_y, hits]) => {
            fields!(line, "aatouch v=1 seq=" => seq, " kind=sum count=" => n,
                " min_x=" => position(min_x), " max_x=" => position(max_x),
                " min_y=" => position(min_y), " max_y=" => position(max_y), " rail_hits=" => hits);
        }
        (91, &[clim, w, h, wm, hm, req_w, req_h, req_dpi, real]) => {
            fields!(line, "aavcfg v=1 wide=1 clim=" => clim, " w=" => size(w), " h=" => size(h),
                " wm=" => size(wm), " hm=" => size(hm), " req_w=" => req_w, " req_h=" => req_h,
                " req_dpi=" => req_dpi, " req_real=" => dpi(real));
        }
        (92, &[clim, w, h, d, real, wm, hm]) => {
            fields!(line, "aavcfg v=1 wide=0 clim=" => clim, " w=" => size(w), " h=" => size(h),
                " dpi=" => dpi(d), " real=" => dpi(real), " wm=" => size(wm), " hm=" => size(hm));
        }
        (93, &[w, h, d, sw, sh, x, y, pw, ph, lw, lh, wide, fix]) => {
            fields!(line, "dm=" => size(w), "x" => size(h), "@" => dpi(d),
                " sv=" => size(sw), "x" => size(sh), "@" => position(x), "," => position(y),
                " parent=" => size(pw), "x" => size(ph), " lp=" => position(lw),
                "," => position(lh), " wide=" => wide);
            line.add(match fix { -1 => b" fix=null", 0 => b" fix=0", 1 => b" fix=1", _ => return None })?;
        }
        (94, &[wide, w, h, d, sw, sh, x, y, hw, hh, a, b, c, e, f, g, i, j]) => {
            let parent = |p: i32| p.clamp(-2, 9999);
            fields!(line, "aadisp v=2 wide=" => wide, " dm_w=" => metric(w), " dm_h=" => metric(h),
                " dm_dpi=" => if d > 0 { dpi(d) } else { -1 },
                " surf_w=" => measured(sw), " surf_h=" => measured(sh),
                " loc_x=" => if sw < 0 { -1 } else { position(x) },
                " loc_y=" => if sh < 0 { -1 } else { position(y) },
                " holder_w=" => measured(hw), " holder_h=" => measured(hh),
                " p0_w=" => parent(a), " p0_h=" => parent(b), " p1_w=" => parent(c),
                " p1_h=" => parent(e), " p2_w=" => parent(f), " p2_h=" => parent(g),
                " p3_w=" => parent(i), " p3_h=" => parent(j));
        }
        (95, &[seq, w, h, wm, hm, reg_w, reg_h, live_w, live_h, last_w, last_h, d, real]) => {
            let (sw, sh) = if live_w > 0 && live_h > 0 { (live_w, live_h) } else { (last_w, last_h) };
            fields!(line, "aacompact v=2 seq=" => seq, " vid=" => size(w), "x" => size(h),
                " margin=" => size(wm), "x" => size(hm), " reg=" => size(reg_w), "x" => size(reg_h),
                " surf=" => size(sw), "x" => size(sh), " den=" => size(sw), "x" => size(sh),
                " dpi=" => dpi(d), " real=" => dpi(real));
        }
        (96, &[seq, act, raw_x, raw_y, out_x, out_y, dx, dy, x, y]) => {
            fields!(line, "aatouch v=1 seq=" => seq, " kind=ev act=" => act, " raw=" => raw_x, "," => raw_y,
                " out=" => out_x, "," => out_y, " den=" => size(dx), "x" => size(dy),
                " off=" => position(x), "," => position(y));
        }
        (97, &[seq, n, a, b, c, d, e, f, g, h, dx, dy, clamp]) => {
            fields!(line, "aatouch v=1 seq=" => seq, " kind=sum n=" => n, " raw_min=" => a, "," => b,
                " raw_max=" => c, "," => d, " out_min=" => e, "," => f, " out_max=" => g,
                "," => h, " den=" => size(dx), "x" => size(dy), " clamp=" => clamp);
        }
        (98, &[seq, why, clim, declared]) => {
            fields!(line, "aaside v=2 seq=" => seq, " why=" => why,
                " clim=" => clim, " dpi=" => dpi(declared));
        }
        (99, &[seq, event, a, b, c, d, bh, dh]) => {
            let wide = |low: i32, high: i32| (i64::from(high) << 32) | i64::from(low as u32);
            let mut a = a.max(-1);
            let mut b = wide(b,bh);
            let mut c = c.max(-9999);
            let mut d = wide(d,dh);
            match event {
                3 => b = b.clamp(-1,99_999_999),
                4 => b = i64::from(elapsed_seconds(b)),
                6 => c = c.max(-1),
                7 => (a, b) = super::control::delivered_slot(a)?,
                8 => b = b.max(-1),
                10 => a = a.min(9999),
                11 if a > 9 => a = -1,
                13 if a == 1 => d = d.clamp(-255,255),
                13 if (4..=7).contains(&a) => d = i64::from(elapsed_seconds(d)),
                15 if a == 2 => b = b.clamp(-1,99999),
                15 if !(-1..=7).contains(&d) => d = -1,
                17 => { b = b.clamp(-1,65535); c = c.min(9999); }
                _ => {}
            }
            fields!(line, "aactl v=1 seq=" => seq, " ev=" => event,
                " a=" => a, " b=" => b.clamp(-255,i64::from(i32::MAX)) as i32,
                " c=" => c, " d=" => d.clamp(-255,i64::from(i32::MAX)) as i32);
        }
        (110, &[w,h,d,view_w,view_h]) if w>0 && h>0 => {
            fields!(line, "v1;" => size(w), ";" => size(h), ";" => dpi(d), ";" => size(view_w),
                ";" => size(view_h));
        }
        (102, &[since, valid, done, failed, replaced, malformed, last, operations]) => {
            fields!(line, "v1;" => since.clamp(0, 99_999_999), ";" => dpi(valid), ";" => dpi(done),
                   ";" => dpi(failed), ";" => dpi(replaced), ";" => dpi(malformed),
                   ";" => last.clamp(-1,26), ";" => operations.clamp(0,99));
        }
        (103, &[seq, rev, step, kind, meters, speed, why, sent, keeping, turn, previous, lo, hi, al, ah, dl, dh]) => {
            let long = |l: i32, h: i32| i64::from(h) << 32 | i64::from(l as u32);
            let (now, at, until) = (long(lo,hi),long(al,ah),long(dl,dh));
            let held = sent == 0 && why != 0;
            let target = if sent == 2 { -1 } else if held { turn } else { kind };
            let view = if sent == 2 { -1 } else if held && keeping == 0 { previous } else { meters };
            let age = if at < 0 || now < at { -1 } else { now.saturating_sub(at).min(600_000) as i32 };
            let wait = if held { until.saturating_sub(now).clamp(0,15_000) as i32 } else { 0 };
            fields!(line, "navfilter v=1 seq=" => seq, " rev=" => rev, " step=" => step,
                " type=" => kind.clamp(0,65535), " base=" => meters.clamp(-1,10_000_000),
                " target=" => target.clamp(-1,65535), " view=" => view.clamp(-1,10_000_000),
                " age=" => age, " kmh=" => speed.clamp(-1,510), " wait=" => wait,
                " why=" => why, " tx=" => sent);
        }
        (104, &[seq, kind, ty, primary, event, side, scope, decision, meters]) => {
            fields!(line, "navmain v=1 seq=" => seq, " kind=" => kind, " type=" => ty.clamp(0,65536),
                " primary=" => primary, " event=" => event.clamp(-1,255), " side=" => side.clamp(0,255),
                " scope=" => scope, " decision=" => decision, " meters=" => meters.min(10_000_000));
        }
        (105, &[seq, status, why, lanes, dirs, preferred, recommended, ambiguous, selected, output]) => {
            fields!(line, "navlegacy v=2 seq=" => seq, " status=" => status, " reason=" => why,
                " lanes=" => lanes, " dirs=" => dirs, " preferred=" => preferred, " recommended=" => recommended,
                " ambiguous=" => ambiguous, " selected=" => selected, " output=" => output);
        }
        (106, &[act, kmh, lo, hi, al, ah]) => {
            let now = i64::from(hi) << 32 | i64::from(lo as u32);
            let at = i64::from(ah) << 32 | i64::from(al as u32);
            let elapsed = now.saturating_sub(at).clamp(0,600_000) as i32;
            fields!(line, "navhold v=1 act=" => act, " kmh=" => kmh.clamp(-1,510), " quiet=" => elapsed/1000);
        }
        (107, &[stopped, status]) => {
            fields!(line, "oemsound v=1 stop=" => stopped, " status=" => status);
        }
        (108, &[live]) => {
            fields!(line, "navstop v=1 live=" => i32::from(live != 0), " release=" => 1);
        }
        (109, &[flags, _, _, _, _, _, _, _, ref x @ ..]) if (1..=15).contains(&flags) => {
            let &[a,b,ch,interval,ty,w,h,d,sid,states,pos,lanes,ml,ms,md,mp,turns,dist,st,last,start,..] = x else {
                return None;
            };
            if flags & 1 != 0 {
                fields!(line, "navproto v=1 major=" => a, " minor=" => b);
            }
            if flags & 2 != 0 {
                if line.1 != 0 { line.add(b"\n")?; }
                fields!(line, "navinit v=1 channel=" => ch, " interval=" => interval,
                    " type=" => ty, " width=" => w, " height=" => h, " depth=" => d);
            }
            if flags & 4 != 0 {
                if line.1 != 0 { line.add(b"\n")?; }
                fields!(line, "navsession v=1 sid=" => sid, " state=" => states, " position=" => pos,
                    " lanestate=" => lanes, " maxlanes=" => ml, " maxsteps=" => ms, " maxdest=" => md,
                    " maxposdest=" => mp, " lturn=" => turns, " ldist=" => dist, " status=" => st,
                    " last=" => last);
            }
            if flags & 8 != 0 {
                if line.1 != 0 { line.add(b"\n")?; }
                fields!(line, "navstart v=1 sid=" => start);
            }
        }
        (100, &[state, fails, last, ok, refused, tx, rx, owner, layout, fp, lc, rc, compact]) => {
            fields!(line, "v2;" => state.clamp(0, 4), ";" => fails.clamp(0, 2), ";" => last.clamp(0, 3),
                ";" => ok.clamp(0, 99), ";" => refused.clamp(0, 99), ";" => dpi(tx), ";" => dpi(rx),
                ";" => if matches!(owner, 1 | 10..=16) { owner } else { 0 },
                ";" => if (0..=7).contains(&layout) { layout } else { 1 });
            if (0..1_000_000).contains(&fp) {
                fields!(line, ";" => lc.clamp(0, 20), ";" => rc.clamp(0, 20),
                    ";" => i32::from(compact == 1), ";" => fp);
            }
        }
        _ => return None,
    }
    Some(line.1)
}

pub(super) fn record(op: i32, v: &[i32], dst: &ByteArray<'_>) -> Option<i32> {
    let mut buf = [0u8; 512];
    let v = match (op, v.len()) {
        (93, 38) => v.get(7..20)?,
        (94, 38) => v.get(20..)?,
        _ => v,
    };
    // Preserve each historical maximum when borrowing a common output array.
    let limit = if matches!(op, 109 | 218 | 222) { 512 } else { 384 };
    let n = encode(op, v, buf.get_mut(..limit)?)?;
    dst.write(0, buf.get(..n)?).ok()?;
    Some(n as i32)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parking_proof_keeps_brake_release_and_unsupported_distinct() {
        // P does not imply brake applied. No exact speed goes to the log.
        let mut buf=[0;192];
        for (row,want) in [
            ([9,0,1,0,0,0], "aapark v=1 link=9 moving=0 p=1 brake=0 epb=0 reg=0"),
            ([9,0,1,1,-1,1], "aapark v=1 link=9 moving=0 p=1 brake=1 epb=-1 reg=1"),
            ([9,71,0,-1,1,1], "aapark v=1 link=9 moving=1 p=0 brake=-1 epb=1 reg=1"),
            ([9,-1,3,255,-1,4], "aapark v=1 link=9 moving=-1 p=-1 brake=-1 epb=-1 reg=-1"),
        ] {
            let n=encode(232,&row,&mut buf).unwrap();
            assert_eq!(want.as_bytes(),&buf[..n]);
        }
        assert_eq!(encode(232,&[0;5],&mut buf),None);
        assert_eq!(encode(232,&[0;7],&mut buf),None);
    }
    #[test]
    fn pointer_event_projection_preserves_legacy_field_order() {
        let row=core::array::from_fn::<_,48,_>(|n|n as i32);
        for (op, flags, raw) in [
            (90,90,&[0,1,2,3,4,5,6][..]),
            (231,90,&[7,8,9,10,11,12,13][..]),
            (96,96,&[14,0,3,4,5,6,1,2,7,8][..]),
            (97,97,&[15,16,17,19,18,20,21,23,22,24,1,2,25][..]),
        ] {
            let mut a=[0;384];
            let mut b=a;
            assert_eq!(encode(op,&row,&mut a).unwrap(),encode(flags,raw,&mut b).unwrap());
            assert_eq!(a,b);
        }
    }
    #[test]
    fn service_journal_bounds_and_units() -> Result<(), &'static str> {
        let mut buf = [0; 512];
        let mut row = [i32::MAX; 35];
        for (index, n) in [
            (1, 3),
            (2, 3),
            (4, 100000),
            (5, 1999000),
            (6, 200000),
            (7, 200000),
            (10, 2),
            (11, 50000000),
            (12, 200000),
            (13, 31536000),
            (14, 100),
            (15, 50000000),
            (16, 31536000),
            (17, 200000),
            (18, 2000000),
            (19, 31536000),
            (20, 128),
            (21, 128),
            (24, 256),
            (25, 4096),
            (26, 256),
            (29, 1),
            (30, 1),
        ] {
            *row.get_mut(index).ok_or("known field")? = n;
        }
        let n = encode(222, &row, &mut buf).ok_or("bounded v1 row")?;
        let s = core::str::from_utf8(buf.get(..n).ok_or("complete buffer")?)
            .map_err(|_| "ASCII log")?;
        assert!(s.contains(" radv=1 ropen=1 rrx=2147483647") && s.ends_with(" rbad=2147483647"));
        assert_eq!(encode(222, &row[..34], &mut buf), None);
        let mut newer = [0; 38];
        newer[..35].copy_from_slice(&row);
        newer[35..].copy_from_slice(&[3, 3, 100000]);
        let n = encode(222, &newer, &mut buf).ok_or("bounded v2 row")?;
        let s = core::str::from_utf8(buf.get(..n).ok_or("complete buffer")?)
            .map_err(|_| "ASCII log")?;
        assert!(s.starts_with("aagal v=2 ") && s.ends_with(" seed=3 seen=3 txsoc=100000"));
        Ok(())
    }

    #[test]
    fn queue_report_keeps_the_media_and_voice_counters_separate() -> Result<(), &'static str> {
        let mut buf = [0; 384];
        let mut v = [0; 48];
        v[0] = 7;
        v[32..].copy_from_slice(&[
            80, 2, 101, 0, 214, 141, 0, 2, 1, -622, 338, 337, 1, 639, 5555, 430,
        ]);
        let n = encode(234, &v, &mut buf).ok_or("aabuf record")?;
        assert_eq!(buf.get(..n),Some(b"aabuf v=1 link=7 lead_ms=80 primed=2 warm=101 fail=0 queued=214 over=141 badlag=0 reset=2 gap=1 skew=-622 holds=338 done=337 abort=1 ahead=639 spent=5555 peak=430".as_slice()));
        let n = encode(218, &v, &mut buf).ok_or("aaav record")?;
        assert!(buf
            .get(..n)
            .is_some_and(|s| s.starts_with(b"aaav v=2 ") && s.ends_with(b"bound=0")));
        Ok(())
    }
    #[test]
    fn playout_journal_has_a_bounded_numeric_schema() {
        let mut buf=[0;512];
        let mut row=[i32::MAX;32];
        for (index,n) in [(1,1),(2,20),(3,1),(4,5000),(5,1),(6,61000),(7,61000),(8,1),(9,5),
            (18,-500),(19,500),(20,100),(21,2),(23,1),(24,500)]{row[index]=n;}
        let n=encode(218,&row,&mut buf).unwrap();
        let s=core::str::from_utf8(&buf[..n]).unwrap();
        assert!(s.starts_with("aaav v=2 ") && s.ends_with(" bound=2147483647"));
        assert!(s.contains(" elapsed=500 done=2147483647 abort=2147483647 samples="));
        for size in 0..32 {
            assert_eq!(encode(218,&row[..size],&mut buf).is_some(),size==24);
        }
    }

    #[test]
    fn audio_reports_are_bounded() {
        let mut out=[0;64];
        for (inputs,expected) in [
            ([0,9,-1,-1], b"aapcm v=1 ev=0 ms=0".as_slice()),
            ([1,1,0,1], b"aafocus v=1 ev=1 ms=99999".as_slice()),
            ([2,4,100,0], b"aapriority v=1 ev=4 ms=100".as_slice()),
        ] {
            let n = encode(111,&inputs,&mut out).unwrap();
            assert_eq!(&out[..n],expected);
        }
        for kind in [1,2,3] { assert_eq!(encode(111,&[kind,1,99,0],&mut out),None); }
    }
    #[test]
    fn full_width_ms_and_empty_surfaces() {
        for n in [i64::MIN,-1,0,999,1000,1<<32,99_999_999_999,100_000_000_000,i64::MAX] {
            assert_eq!(elapsed_seconds(n), (n/1000).clamp(0,99_999_999) as i32);
        }
        assert_eq!(encode(110, &[0,720,180,0,0], &mut [0;64]),None);
    }
    #[test]
    fn bounds_and_absence_do_not_change_the_wire_grammar() {
        let mut bytes = [0u8; 384];
        let rows: &[(i32, &[i32], &str)] = &[
            (104, &[1,32774,70000,-1,-2,300,0,2,10000001],
                "navmain v=1 seq=1 kind=32774 type=65536 primary=-1 event=-1 side=255 scope=0 decision=2 meters=10000000"),
            (105, &[1,2,3,4,5,6,7,8,1,2],
                "navlegacy v=2 seq=1 status=2 reason=3 lanes=4 dirs=5 preferred=6 recommended=7 ambiguous=8 selected=1 output=2"),
            (106, &[1,800,1,1,-999,0], "navhold v=1 act=1 kmh=510 quiet=1"),
            (106, &[2,-7,1,0,5,0], "navhold v=1 act=2 kmh=-1 quiet=0"),
            (107, &[1,-1], "oemsound v=1 stop=1 status=-1"),
            (108, &[3], "navstop v=1 live=1 release=1"),
            (109, &[15,0,0,0,0,0,0,0,6,1,13,1000,5,1920,720,2,1,2,3,4,5,6,7,8,9,10,11,-1,2],
                "navproto v=1 major=6 minor=1\nnavinit v=1 channel=13 interval=1000 type=5 width=1920 height=720 depth=2\nnavsession v=1 sid=1 state=2 position=3 lanestate=4 maxlanes=5 maxsteps=6 maxdest=7 maxposdest=8 lturn=9 ldist=10 status=11 last=-1\nnavstart v=1 sid=2"),
            (103, &[1,12,3,8,300,60,2,0,0,8,990,5200,0,4200,0,6700,0],
                "navfilter v=1 seq=1 rev=12 step=3 type=8 base=300 target=8 view=990 age=1000 kmh=60 wait=1500 why=2 tx=0"),
            (90, &[1,2,-20000,20000,0,3,2], "aatouch v=1 seq=1 kind=sum count=2 min_x=-9999 max_x=9999 min_y=0 max_y=3 rail_hits=2"),
            (91, &[0,1,2,3,4,5,6,7,8000], "aavcfg v=1 wide=1 clim=0 w=1 h=2 wm=3 hm=4 req_w=5 req_h=6 req_dpi=7 req_real=999"),
            (92, &[1,1920,1080,338,276,-1,0], "aavcfg v=1 wide=0 clim=1 w=1920 h=1080 dpi=338 real=276 wm=0 hm=0"),
            (93, &[0,0,0,-1,-1,0,0,0,0,-1,-2,0,-1], "dm=0x0@0 sv=0x0@0,0 parent=0x0 lp=-1,-2 wide=0 fix=null"),
            (94, &[0,0,0,0,-1,-1,0,0,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1],
             "aadisp v=2 wide=0 dm_w=-1 dm_h=-1 dm_dpi=-1 surf_w=-1 surf_h=-1 loc_x=-1 loc_y=-1 holder_w=-1 holder_h=-1 p0_w=-1 p0_h=-1 p1_w=-1 p1_h=-1 p2_w=-1 p2_h=-1 p3_w=-1 p3_h=-1"),
            (95, &[1,1280,720,1,2,3,4,0,1,1200,720,240,276], "aacompact v=2 seq=1 vid=1280x720 margin=1x2 reg=3x4 surf=1200x720 den=1200x720 dpi=240 real=276"),
            (96, &[1,2,3,4,5,6,7,8,9,10], "aatouch v=1 seq=1 kind=ev act=2 raw=3,4 out=5,6 den=7x8 off=9,10"),
            (97, &[1,2,3,4,5,6,7,8,9,10,11,12,13], "aatouch v=1 seq=1 kind=sum n=2 raw_min=3,4 raw_max=5,6 out_min=7,8 out_max=9,10 den=11x12 clamp=13"),
            (98, &[8,3,1,1000], "aaside v=2 seq=8 why=3 clim=1 dpi=999"),
            (110, &[1920,1080,334,-2,10011],"v1;1920;1080;334;0;9999"),
            (99, &[1,7,2,0,3,1,0,0],"aactl v=1 seq=1 ev=7 a=356517120 b=5 c=3 d=1"),
            (99, &[2,7,21,0,1,2,0,0],"aactl v=1 seq=2 ev=7 a=354419974 b=5 c=1 d=2"),
            (99, &[3,7,11,0,2,1,0,0],"aactl v=1 seq=3 ev=7 a=356517131 b=4 c=2 d=1"),
            (99, &[4,15,0,16,2,8,0,0],"aactl v=1 seq=4 ev=15 a=0 b=16 c=2 d=-1"),
            (99, &[5,15,1,0,0,7,0,0],"aactl v=1 seq=5 ev=15 a=1 b=0 c=0 d=7"),
            (99, &[6,15,2,111111,0,20,0,0],"aactl v=1 seq=6 ev=15 a=2 b=99999 c=0 d=20"),
            (99, &[3,6,-99,1,-80,-27,0,-1],"aactl v=1 seq=3 ev=6 a=-1 b=1 c=-1 d=-27"),
            (99, &[4,8,65,-88,3,5,-1,0],"aactl v=1 seq=4 ev=8 a=65 b=-1 c=3 d=5"),
            (99, &[5,4,13,0,0,0,1,0],"aactl v=1 seq=5 ev=4 a=13 b=4294967 c=0 d=0"),
            (99, &[6,13,6,4,4731,2011,0,0],"aactl v=1 seq=6 ev=13 a=6 b=4 c=4731 d=2"),
            (99, &[7,17,0,70000,-10000,21,0,0],"aactl v=1 seq=7 ev=17 a=0 b=65535 c=-9999 d=21"),
            (99, &[1,2,-8,-999,-99999,123,-1,0], "aactl v=1 seq=1 ev=2 a=-1 b=-255 c=-9999 d=123"),
            (100, &[4,2,3,0,9999,2000,100,4,10,-1,99,-1,2], "v2;4;2;3;0;99;999;100;0;1"),
            (100, &[3,0,3,18,0,5,2,1,7,12345,4,5,1], "v2;3;0;3;18;0;5;2;1;7;4;5;1;12345"),
        ];
        for &(op, v, expected) in rows {
            let n = encode(op, v, &mut bytes);
            assert_eq!(n, Some(expected.len()));
            assert_eq!(bytes.get(..expected.len()), Some(expected.as_bytes()));
            assert_eq!(encode(op, v, &mut []), None);
            assert_eq!(encode(op, &[], &mut bytes), None);
        }
    }
}
