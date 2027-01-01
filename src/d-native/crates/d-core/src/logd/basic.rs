// SPDX-License-Identifier: GPL-3.0-or-later
//! `logfilter.sh` 바이트 패리티 이식(B-01..19). 함수 이름·순서는 셸과 같게 둔다.

use super::glob::gm;
use super::shared::{
    after, after_last, before, before_last, bt_guard_event, canon, cat, chop, chop_end, clock_ms_shape, clock_secs, cp_link_event, cp_link_int_ok,
    cp_link_message, day_shape, diag_int, digits, ew, fixed_fields, has, has2, is_file, is_link, millis, nb, num, put, ranged, request_reattach,
    root, stamp_shape, sw, tokens, trim_end, trim_start, upper, uptime_raw, uptime_secs, wall_now, words, write_atomic, write_file, Gate, Nav, B,
};
use super::{FeedStatus, Filter, Start};
use std::path::{Path, PathBuf};

mod aa_tcp;
mod aa_timing;
mod aa_video;
mod live;
mod projection_net;
pub(crate) use aa_tcp::listen_failure;
pub(crate) use aa_video::milestone;

// Events 18 and 19 share the older command envelope, but the four
// payload values are narrow enums. Keep the original event 1..17 range.
fn current_control_fields(fields: &[u8]) -> bool {
    let mut values = tokens(fields).skip(2).map(|field| num(after(field, b"=")));
    let Some(event @ (18 | 19)) = values.next() else { return true };
    let (Some(a), Some(b), Some(c), Some(d)) =
        (values.next(), values.next(), values.next(), values.next()) else { return false };
    if event == 19 {
        // Session and current temperature profile. Bounds are half degrees.
        return (0..=5).contains(&b) && matches!((a, c, d),
            (0 | 1, 33, 55) | (2, 34, 64) | (3..=5, 34, 54));
    }
    // Direction reason, normalized vent mode, AUTO state, write permission.
    if !matches!(b, -1..=4 | 10) || !(-1..=1).contains(&c) || !(-1..=2).contains(&d) {
        return false;
    }
    match a {
        0 => true, // Preserve inconsistent enablement reports for diagnostics.
        1 => d <= 0,
        2 => d > 0 && matches!(b, 4 | 10),
        3 => d > 0 && b <= 0,
        4 => d > 0 && (1..=3).contains(&b) && c == -1,
        5 => d > 0 && (1..=3).contains(&b) && c >= 0,
        6 => (b, c, d) == (-1, -1, -1),
        _ => false,
    }
}

// Compare fields only after validating the complete production schema.
// A carried startup mark, a disabled option and an OEM write refusal
// must not manufacture another incident.
pub(crate) fn control_failure(msg: &[u8]) -> Option<u8> {
    if !has(msg, b" aactl v=1 ") || !has_src(msg, b"aa", b"aactl") {
        return None;
    }
    let fields = after_word(msg, b"aactl");
    let event = if has(fields, b" ev=13 a=6 b=4 ") || has(fields, b" ev=13 a=7 b=4 ")
        || has(fields, b" ev=13 a=1 ") && has(fields, b" c=2 ") {
        13 // Full LISTEN bursts or an unrecoverable callback during startup.
    } else if has(fields, b" ev=12 ") && has(fields, b" c=9 ") {
        12 // BAD_THREW in the message handler.
    } else if has(fields, b" ev=9 ") && fields.ends_with(b" d=15") {
        9 // R_THREW while processing SET.
    } else if has(fields, b" ev=2 a=5 ") || has(fields, b" ev=2 a=8 ") {
        2 // State storage or start hook failure.
    } else {
        return None;
    };
    fixed_fields(AACTL, fields).then_some(event)
}

const NAV_LINE_CAP: i32 = 16384;
const NAV_BYTE_CAP: i32 = 2097152;
const EVENT_LINE_CAP: i32 = 2048;
const EVENT_BYTE_CAP: i32 = 1048576;
const HUD_PER_MIN: i32 = 180;
const BTDEV_KEEP: usize = 16;
const BTDEV_FAIL_MAX: i32 = 3;
const BTDEV_REARM: i32 = 20;

const CONNMASK: &[u8] = b"v:1:1 seq:1:99999999 site:1:3 mask:-1:15 gpm:-1:255 mode:-1:255 type:-1:255 transfer:-1:255 cur:-1:15 same:-1:1";
const CONNSTATUS: &[u8] = b"v:1:1 seq:1:99999999 status:-1:15 type:-1:255 transfer:-1:255 caller:0:5";
const CONNSELECT: &[u8] = b"v:1:1 seq:1:99999999 sw:0:99999999 reason:0:24 ttype:-1:255 ttransfer:-1:255 ptype:-1:255 ptransfer:-1:255 status:-1:15";
const CONNCANCEL: &[u8] = b"v:1:1 seq:1:99999999 sw:0:99999999 cause:1:4 value:-1:255";
const CONNBT: &[u8] = b"v:1:1 seq:1:99999999 gen:0:99999999 acl:-1:9999999 uuid:-1:9999999 hfp1:-1:9999999 hfp2:-1:9999999 rf:-1:9999999";
const PPSTATE: &[u8] = b"v:1:1 src:1:99999999 seq:1:2147483647 lost:0:2147483647 sec:0:2147483647 ms:0:999 ev:0:14 sel:0:99999999 gen:0:99999999 target:0:2 phase:0:6 confirmed:0:1 queued:0:1 other:0:99999999 spp:0:1 cp:-1:99999999 cps:-1:3 aa:-1:99999999 aas:-1:3 same:-1:1";
const CONNTABLE: &[u8] = b"v:1:1 seq:1:99999999 op:1:5 type:-1:2 status:-1:15 live:-1:1 mask:-1:15 oem:-1:15 gpm:-1:255 why:0:16 match:-1:1";
const SWITCHOTHER: &[u8] = b"v:1:1 seq:1:99999999 sw:0:99999999 op:1:5 type:-1:2 mask:-1:15 why:0:15";
const CPSTOP: &[u8] = b"v:1:1 seq:1:99999999 op:1:8 gen:0:99999999 sgen:0:99999999 try:0:3 ret:-1:20 ctl:-1:15 cev:0:3 cage:-1:999999 comp:0:9 live:0:1 age:-1:99999999 stop:-1:999999";
const CPSTOP2: &[u8] = b"v:2:2 seq:1:99999999 op:1:8 gen:0:99999999 sgen:0:99999999 try:0:3 ret:-1:20 ctl:-1:15 cev:0:3 cage:-1:999999 comp:0:9 live:0:1 age:-1:99999999 stop:-1:999999 why:1:8";
const CALLSUB: &[u8] = b"v:1:1 seq:1:99999999 op:1:6 gen:0:99999999 try:0:3 cs:-1:3 cu:-1:3";
const CALLKEY: &[u8] = b"v:2:2 seq:1:99999999 down:0:1 wl:0:1 stat:-1:99 scr:-1:99 call:-1:99 cpc:-1:1 speech:-1:99 bt:-1:1 lp:-1:1 rv:-1:1 open:0:3";
const CALLSTOCK: &[u8] = b"v:1:1 seq:1:99999999 act:-1:99 lng:0:1 can:0:1 wl:0:1 stat:-1:99 scr:-1:99 cpc:-1:1 bt:-1:1 lp:-1:1 rv:-1:1 tmu:-1:1 br:0:9";
const NOWSUB: &[u8] = b"v:1:1 seq:1:99999999 op:1:7 gen:0:99999999 try:0:3 np:-1:4 fin:-1:1";
const AACLIM: &[u8] = b"v:1:1 seq:1:99999999 kind:1:2 code:0:15 a:-1:99 b:-1:99 own:-1:99 last:-1:99";
const AASIDE: &[u8] = b"v:2:2 seq:1:99999999 why:1:4 clim:0:1 dpi:0:999";
const AACTL: &[u8] = b"v:1:1 seq:1:99999999 ev:1:19 a:-1:2147483647 b:-255:2147483647 c:-9999:2147483647 d:-255:2147483647";
const AAAUDIO: &[u8] = b"v:1:1 seq:1:99999999 ch:0:99 mode:0:9 frames:1:99 aac:0:1 buf:0:1";
const AAPLAY: &[u8] = b"v:1:1 gen:0:16777215 try:1:2 res:0:10 step:0:4 ms:0:999999 wl:0:2 guard:-1:255 focus:-1:9 held:-1:1 play:-1:1";
const CPTHEME: &[u8] = b"v:1:1 seq:1:99999999 ev:1:2 up:0:99999999 st:-1:3 why:0:99 att:-1:99999999 first:-1:99999999 n:0:9999";
const CPTHEME2: &[u8] = b"v:2:2 seq:1:99999999 ev:1:3 up:0:99999999 st:-1:5 why:0:99 att:-1:99999999 first:-1:99999999 n:0:9999 wk:0:3";
const CPSESS: &[u8] = b"v:1:1 seq:1:99999999 ev:1:3 n:1:9999 tr:-1:9 up:-1:99999999 st:-1:3 why:0:99 id:0:1 cr:0:1 trd:0:1 rp:0:1 dur:-1:99999 c32:-1:99 c35:-1:99 k32:-1:999999 k35:-1:999999 sk:-1:1 sr:-1:99 sy:-1:1 sm:-1:9999";
const CPSESSX: &[u8] = b"v:1:1 seq:1:99999999 n:1:9999 okn:0:9999 ce:0:1";
const CPSESS2: &[u8] = b"v:2:2 seq:1:99999999 ev:1:3 n:1:9999 tr:-1:9 up:-1:99999999 st:-1:5 why:0:99 id:0:1 cr:0:1 trd:0:1 rp:0:1 dur:-1:99999 c32:-1:99 c35:-1:99 k32:-1:999999 k35:-1:999999 sk:-1:1 sr:-1:99 sy:-1:1 sm:-1:9999 kr:0:9999 ka:0:9999 gd:0:2 ge:-1:8 ow:-1:1 sw:-1:1 hd:0:1 gn:0:9999";
const CPLAYOUT: &[u8] = b"v:1:1 seq:1:99999999 ev:1:3 n:1:9999 info:0:1 vspi:-1:999999 panels:-1:99 area:-1:1 edge:-1:9 w:-1:9999 h:-1:9999 wmm:-1:9999 hmm:-1:9999 disp:-1:9 tgate:-1:1 treply:-1:1 theme:-1:1 only:-1:1 setup:0:1 offer:-1:15 en:-1:15 sg:-1:1 sp:-1:1 streams:-1:127";
const CPLAYOUT2: &[u8] = b"v:2:2 seq:1:99999999 ev:1:3 n:1:9999 info:0:1 vspi:-1:999999 panels:-1:99 area:-1:1 edge:-1:9 w:-1:9999 h:-1:9999 wmm:-1:9999 hmm:-1:9999 disp:-1:9 tgate:-1:1 treply:-1:1 theme:-1:1 only:-1:1 il:-1:3 iv:-1:1 ia:-1:2 ifst:-1:1 setup:0:1 offer:-1:15 en:-1:15 sg:-1:1 sp:-1:1 sb:-1:4 lt:-1:1 ls:-1:7 lg:-1:3 lw:-1:1 lo:-1:15 tx:-1:9999 streams:-1:127 s0:-1:13 s1:-1:13 s2:-1:13 s3:-1:13";
const THEMEGATE: &[u8] = b"v:1:1 seq:1:99999999 up:0:99999999 ok:0:1 why:0:6 n:1:9999 up0:0:99999999 why0:0:6";
const THEMEGATE2: &[u8] = b"v:2:2 seq:1:99999999 up:0:99999999 ok:0:1 why:0:6 n:1:9999 up0:0:99999999 why0:0:6 wr:0:1";
const CPREQ: &[u8] = b"v:1:1 seq:1:99999999 ev:0:3 n:0:9999 rec:0:1 rx:-1:9999 tx:-1:9999 last:-1:9";
const CPFRAME: &[u8] = b"v:1:1 tx:0:9999 src:1:4 mode:-1:2 vendor:-1:1 cfg5703:-1:1 channel:0:255 rf:-1:1 v4:0:4 v6:0:4 port:7000:7000 bytes:6:512 id:-1:1";
const SPPIN: &[u8] = b"v:1:1 seq:1:99999999 tok:0:99999999 tphase:0:6 vendor:-1:65535 count:-1:2 slot:-1:2 hfp:-1:2 prof:-1:7 hfpk:-1:3";
const SPPSTATE: &[u8] = b"v:1:1 seq:1:99999999 acl:-1:1 a2dp:-1:3 stream:-1:2 busy:-1:1 ready:-1:1 state:-1:255 spp:-1:1 sppst:-1:255";
const SPPCHECK: &[u8] = b"v:1:1 seq:1:99999999 path:0:7 branch:0:5 pre:-1:1 pret:-1:1 ret:0:1 mismatch:-1:1";
const PPDEV: &[u8] = b"v:1:1 seq:1:99999999 line:1:4 no:0:9 cur:0:9";
const CONNFRONT: &[u8] = b"v:1:1 seq:1:99999999 site:1:4 top:-1:3 under:-1:3 hfp:-1:3 slot:-1:4 keep:-1:1 cp:0:15 aa:0:15";
const CONNHOLD: &[u8] = b"v:1:1 seq:1:99999999 site:1:4 lq:-1:2 eu:-1:9 t4:-1:1 cps:-1:99999999 cpl:-1:99999999 aas:-1:99999999 aal:-1:99999999";
const CONNEND: &[u8] = b"v:1:1 seq:1:99999999 type:1:2 status:0:4 held:-1:1 eu:-1:9 ask:-1:99999999 by:0:3 age:-1:99999999";
const CONNATTACH: &[u8] = b"v:1:1 seq:1:99999999 gen:0:99999999 op:1:2 result:0:8 why:0:15 ms:-1:9999999 end:-1:9999999 go:-1:9999999 spp:-1:9999999 s2:-1:9999999";
const AAVER: &[u8] = b"v:1:1 seq:1:99999999 ev:1:6 compat:0:1 state:-1:4 why:0:7";
const TBTOUT: &[u8] = b"v:1:1 seq:1:99999999 path:1:5 type:-1:65535 side:-1:65535 dir:-1:3600 d10:-1:100000000 a5:-65536:65536 a6:-65536:65536 unit:-1:255 bar:-1:255 err:-16:16 win:50:1000";
const HUDTRAP: &[u8] = b"v:1:1 seq:1:99999999 path:1:6 n:0:22 f0:-99999999:99999999 f1:-99999999:99999999 f2:-99999999:99999999 f3:-99999999:99999999 f4:-99999999:99999999 f5:-99999999:99999999 f6:-99999999:99999999 f7:-99999999:99999999 f8:-99999999:99999999 f9:-99999999:99999999 f10:-99999999:99999999 f11:-99999999:99999999 f12:-99999999:99999999 f13:-99999999:99999999 f14:-99999999:99999999 f15:-99999999:99999999 f16:-99999999:99999999 f17:-99999999:99999999 f18:-99999999:99999999 f19:-99999999:99999999 f20:-99999999:99999999 f21:-99999999:99999999 proj:-1:1 skip:0:9999";
const HUDTURN: &[u8] = b"v:1:1 seq:1:99999999 path:1:8 len:0:255 b0:-1:255 b1:-1:255 b2:-1:255 b3:-1:255 b4:-1:255 proj:-1:1 skip:0:9999";
const HUDPE: &[u8] = b"v:1:1 seq:1:99999999 path:3:8 id:3:12 len:0:8 b0:-1:255 b1:-1:255 b2:-1:255 b3:-1:255 b4:-1:255 b5:-1:255 b6:-1:255 b7:-1:255 proj:-1:1 skip:0:9999";
const HUDSUB2C: &[u8] = b"v:1:1 seq:1:99999999 path:1:4 a0:-99999999:99999999 a1:-99999999:99999999 a2:-99999999:99999999 a3:-99999999:99999999 a4:-99999999:99999999 a5:-99999999:99999999 a6:-99999999:99999999 a7:-99999999:99999999 a8:-99999999:99999999 proj:-1:1 skip:0:9999";
const HUDREMAIN: &[u8] = b"v:1:1 seq:1:99999999 path:4:4 dist:-99999999:99999999 unit:-99999999:99999999 dec:-99999999:99999999 tg:-99999999:99999999 proj:-1:1 skip:0:9999";
const HUDINT: &[u8] = b"v:1:1 seq:1:99999999 path:4:4 type:6116:6124 n:0:16 a0:-99999999:99999999 a1:-99999999:99999999 a2:-99999999:99999999 a3:-99999999:99999999 a4:-99999999:99999999 a5:-99999999:99999999 a6:-99999999:99999999 a7:-99999999:99999999 a8:-99999999:99999999 a9:-99999999:99999999 proj:-1:1 skip:0:9999";
const BAR_RESULT: &[u8] = b"v:1:1 seq:1:99999999 path:1:2 old:-1:255 new:-1:255 why:0:17 tx:0:2";
const TRAPBAR: &[u8] = b"v:1:1 seq:1:99999999 ev:1:17 path:0:2 bar:-1:100 stock:-1:1 zone:-1:1";
const TRAPHELD: &[u8] = b"v:1:1 seq:1:99999999 ev:18:18 path:1:2 bar:1:100 stock:1:1 zone:1:1 f0:-99999999:99999999 f1:-99999999:99999999 f3:-99999999:99999999 f4:-99999999:99999999 f5:-99999999:99999999 f6:-99999999:99999999 f7:-99999999:99999999 f9:-99999999:99999999 f10:-99999999:99999999 f11:-99999999:99999999 f13:-99999999:99999999 f17:-99999999:99999999 f18:-99999999:99999999 f19:-99999999:99999999 f21:-99999999:99999999";
const TRAPZONE: &[u8] = b"v:1:1 seq:1:99999999 ev:19:19 path:1:2 bar:1:100 stock:1:1 zone:0:0 own:0:1 calls:0:99999999 f0:-99999999:99999999 f1:-99999999:99999999 f2:-99999999:99999999 f3:-99999999:99999999 f4:-99999999:99999999 f5:-99999999:99999999 f6:-99999999:99999999 f7:-99999999:99999999 f9:-99999999:99999999 f10:-99999999:99999999 f11:-99999999:99999999 f13:-99999999:99999999 f17:-99999999:99999999 f18:-99999999:99999999 f19:-99999999:99999999 f21:-99999999:99999999";
const HUDJV: &[u8] = b"v:1:1 seq:1:99999999 ev:1:8 a:-1:65535 b:-1:65535 type:-1:255 lanes:0:8 exit:0:2 side:0:2 mode:0:2 m:-1:99999999 li:-1:65535 si:-1:65535 why:0:17";
const REFRESH: &[u8] = b"v:1:1 seq:1:99999999 k:1:3 ev:1:3 n:0:99999999 s:0:99999 why:0:9";
const ARWIN: &[u8] = b"v:1:1 mode:0:2 kmh:-1:510 win:50:1000";
const CPLABEL: &[u8] = b"v:1:1 hl:0:30 main:0:4 show:0:1 why:0:6";
const NAVLANE: &[u8] = b"v:1:1 seq:0:99999999 step:0:63 lanes:0:16 dirs:0:256 unrep:0:5 pshape:0:2047 rec:0:256 unkrec:0:256";
const NAVPROTO: &[u8] = b"v:1:1 major:-1:65535 minor:-1:65535";
const NAVFILTER: &[u8] = b"v:1:1 seq:1:99999999 rev:0:16777215 step:0:99999999 type:0:65535 base:-1:10000000 target:-1:65535 view:-1:10000000 age:-1:600000 kmh:-1:510 wait:0:15000 why:0:5 tx:0:2";
const NAVHOLD: &[u8] = b"v:1:1 act:1:2 kmh:-1:510 quiet:0:600";
const AAVERSION: &[u8] = b"v:1:1 major:1:6 minor:0:9 file:0:2";
const AARAW: &[u8] = b"v:2:2 on:0:1 slot:0:1 recs:0:2147483647 bytes:0:2147483647 lost:0:2147483647 err:0:4095 rot:0:2147483647 masked:0:2147483647 tx:0:2147483647 ctrl:0:2147483647 txlost:0:2147483647 ctrllost:0:2147483647 txother:0:2147483647 epoch:0:2147483647";
const AA_BUF: &[u8] = b"v:1:1 link:0:2147483647 lead_ms:0:120 primed:0:2147483647 warm:0:2147483647 fail:0:2147483647 queued:-1:500 over:0:2147483647 badlag:0:2147483647 reset:0:2147483647 gap:0:2147483647 skew:-1500:1500 holds:0:2147483647 done:0:2147483647 abort:0:2147483647 ahead:-1500:1500 spent:0:2147483647 peak:0:2147483647";
const AA_PARK: &[u8] = b"v:1:1 link:0:2147483647 moving:-1:1 p:-1:1 brake:-1:1 epb:-1:1 reg:-1:1";
const AA_GAL: &[u8] = b"v:1:1 link:0:2147483647 offer:0:3 sub:0:3 tx:0:2147483647 soc:-1:100000 range:-1:1999000 cap:-1:200000 wh:-1:200000 forecasts:0:2147483647 invalid:0:2147483647 q:-1:2 m:-1:50000000 left:-1:200000 eta:-1:31536000 pct:-1:100 dte:-1:50000000 sec:-1:31536000 min:-1:200000 watt:-1:2000000 dwell:-1:31536000 stops:0:128 charge:0:128 routes:0:2147483647 bad:0:2147483647 legs:0:256 steps:0:4096 dest:0:256 nack:0:2147483647 retry:0:2147483647 radv:0:1 ropen:0:1 rrx:0:2147483647 rdo:0:2147483647 rok:0:2147483647 rbad:0:2147483647";
const AA_GAL2: &[u8] = b"v:2:2 link:0:2147483647 offer:0:3 sub:0:3 tx:0:2147483647 soc:-1:100000 range:-1:1999000 cap:-1:200000 wh:-1:200000 forecasts:0:2147483647 invalid:0:2147483647 q:-1:2 m:-1:50000000 left:-1:200000 eta:-1:31536000 pct:-1:100 dte:-1:50000000 sec:-1:31536000 min:-1:200000 watt:-1:2000000 dwell:-1:31536000 stops:0:128 charge:0:128 routes:0:2147483647 bad:0:2147483647 legs:0:256 steps:0:4096 dest:0:256 nack:0:2147483647 retry:0:2147483647 radv:0:1 ropen:0:1 rrx:0:2147483647 rdo:0:2147483647 rok:0:2147483647 rbad:0:2147483647 seed:0:3 seen:0:3 txsoc:-1:100000";
const AA_AV: &[u8] = b"v:1:1 link:0:2147483647 high:0:1 ch:0:20 sync:0:1 limit:0:5000 vtc:0:1 min:0:61000 max:0:61000 on:0:1 gate:-1:4 start:0:2147483647 opt:0:2147483647 bad:0:2147483647 audio:0:2147483647 video:0:2147483647 pair:0:2147483647 paced:0:2147483647 miss:0:2147483647 skew:-500:500 lag:0:500 wait:0:100 focus:0:2 hints:0:2147483647 clock:0:1";
const AA_AV2: &[u8] = b"v:2:2 link:0:2147483647 high:0:1 ch:0:20 sync:0:1 limit:0:5000 vtc:0:1 min:0:61000 max:0:61000 on:0:1 gate:-1:5 start:0:2147483647 opt:0:2147483647 bad:0:2147483647 audio:0:2147483647 video:0:2147483647 pair:0:2147483647 paced:0:2147483647 miss:0:2147483647 skew:-500:500 lag:0:500 wait:0:100 focus:0:2 hints:0:2147483647 clock:0:1 elapsed:-1:500 done:0:2147483647 abort:0:2147483647 samples:0:2147483647 pre:0:2147483647 post:0:2147483647 late:0:2147483647 bound:0:2147483647";
const AASINK: &[u8] = b"v:1:1 ev:1:2 kind:32789:32789 ok:0:2147483647 fail:0:2147483647";
const AAKIND: &[u8] = b"v:1:1 src:1:2 kind:0:65535 n:1:2147483647 first:0:2147483647";
const AASDP: &[u8] = b"v:1:1 r:0:3 in:0:65533 out:0:65533 id:0:127";
const NAVINIT: &[u8] = b"v:1:1 channel:-1:255 interval:-1:65535 type:-1:255 width:-1:65535 height:-1:65535 depth:-1:255";
const NAVSTART: &[u8] = b"v:1:1 sid:1:99999999";
const PATDIAG: &[u8] = b"v:1:1 ev:1:7 up:0:2147483647 run:0:2147483647 case:0:12 step:0:17 n:0:99 rc:0:255 fail:0:999 gear:-3:99999 gpm:-3:99999 dipo:-3:99999 cps:-3:99999";
const SCENDIAG: &[u8] = b"v:1:1 n:1:40 step:1:12 result:0:3 age:0:9999 up:0:2147483647 seg:0:999999 snap:0:1";
const NAVSESSION: &[u8] = b"v:1:1 sid:0:99999999 state:0:99999999 position:0:99999999 lanestate:0:99999999 maxlanes:0:65535 maxsteps:0:65535 maxdest:0:65535 maxposdest:0:65535 lturn:0:99999999 ldist:0:99999999 status:0:99999999 last:-1:255";
const ROUTESUB: &[u8] = b"v:1:1 gen:0:99999999 op:1:5 ok:-1:1";

/// `filter.stats`의 `rejected_tag_*` 칸(셸 `reject_tag` 순서).
const REJECT_TAGS: [&[u8]; 26] = [
    b"AndroidRuntime", b"libc", b"DEBUG", b"dalvikvm", b"ActivityManager", b"AAProjection", b"CarPlayService", b"MountService", b"A2dpStateMachine",
    b"MediaFocusControl", b"DanpungPPSwitch", b"DanpungPPOwner", b"DanpungLane", b"DanpungCpLanes", b"DanpungPPDelete", b"EV6AAC", b"", b"PhoneProjection",
    b"DiPOManager", b"DanpungPattern", b"MicomAudioManager", b"CarPlay_", b"GalReceiver", b"iAP2", b"BTCMService", b"BTCMStateMachine",
];

/// 고정 행: (본문, 접두 여부, d, e, a).
type Row = (&'static [u8], bool, u8, u8, i8);

const GUIDE_WIDTH: [usize; 12] = [1, 11, 1, 2, 11, 4, 7, 2, 2, 7, 1, 4];

/// Borrow one logcat row for the duration of feed(). Only values retained
/// across calls, or emitted after redaction, need their own storage.
#[derive(Default)]
struct Ln<'a> {
    date: &'a [u8],
    clock: &'a [u8],
    pid: &'a [u8],
    tid: &'a [u8],
    level: &'a [u8],
    tag: &'a [u8],
    msg: &'a [u8],
    stamp: &'a [u8],
}

impl Ln<'_> {
    /// Serialize only the admitted body. The live and incident paths share
    /// the same byte format, including exact tag and header spacing.
    fn render(&self, row: &mut B, body: &[u8]) {
        row.clear();
        for part in [self.date, self.clock, self.pid, self.tid, self.level] {
            row.extend_from_slice(part);
            row.push(b' ');
        }
        row.extend_from_slice(self.tag);
        row.extend_from_slice(b": ");
        row.extend_from_slice(body);
    }
}

fn hexc(c: u8) -> bool {
    c.is_ascii_hexdigit()
}

/// logfilter `MAC`(구분자 `:`/`-`) 17바이트 모양.
fn mac_at(s: &[u8]) -> bool {
    s.len() >= 17
        && (0..6).all(|k| s.get(k * 3).copied().is_some_and(hexc) && s.get(k * 3 + 1).copied().is_some_and(hexc))
        && (0..5).all(|k| matches!(s.get(k * 3 + 2), Some(b':' | b'-')))
}

fn mac_pos(s: &[u8]) -> Option<usize> {
    (0..s.len()).find(|&i| mac_at(s.get(i..).unwrap_or_default()))
}

/// `${s//$MAC/<MAC>}`.
fn mac_mask(s: &[u8]) -> B {
    let mut out = B::with_capacity(s.len());
    let mut i = 0;
    while i < s.len() {
        if mac_at(s.get(i..).unwrap_or_default()) {
            out.extend_from_slice(b"<MAC>");
            i += 17;
        } else {
            out.extend_from_slice(s.get(i..=i).unwrap_or_default());
            i += 1;
        }
    }
    out
}

fn vin_char(c: u8) -> bool {
    c.is_ascii_digit() || (c.is_ascii_alphabetic() && !matches!(c, b'I' | b'O' | b'Q' | b'i' | b'o' | b'q'))
}

/// `has_vin`: 숫자를 하나 이상 품은 VIN 문자 17개 창.
fn has_vin(s: &[u8]) -> bool {
    s.windows(17).any(|w| w.iter().all(|&c| vin_char(c)) && w.iter().any(u8::is_ascii_digit))
}

fn has_d9(s: &[u8]) -> bool {
    s.windows(9).any(|w| w.iter().all(u8::is_ascii_digit))
}

/// `number`: 1..8자리 숫자.
fn number(s: &[u8]) -> bool {
    digits(s) && s.len() <= 8
}

fn signed_number(s: &[u8]) -> bool {
    number(chop(s, b"-"))
}

fn hex32(s: &[u8]) -> bool {
    let n = chop(s, b"0x");
    !n.is_empty() && n.len() <= 8 && n.iter().all(|&c| hexc(c))
}

fn safe_symbol(s: &[u8]) -> bool {
    if s.is_empty() || s.len() > 240 {
        return false;
    }
    if gm(s, b"*[!][A-Za-z0-9_.$/<>();]*") || has_d9(s) || gm(s, b"*[./$]0[0-9]*") {
        return false;
    }
    let u = upper(s);
    if has(&u, b"://") || has(&u, b"SIP:") || has(&u, b"SIPS:") || has(&u, b"TEL:") {
        return false;
    }
    if has_vin(s) {
        return false;
    }
    const PRE: [&[u8]; 30] = [
        b"java.", b"javax.", b"android.", b"dalvik.", b"com.android.", b"com.google.android.", b"com.hkmc.", b"com.daudio.", b"com.tcc.",
        b"com.broadcom.bt.", b"com.ev6.cpwl.", b"kr.danpung.", b"com.mnsoft.", b"com.nemesis.", b"kr.danpung.control.", b"Ljava/", b"Ljavax/",
        b"Landroid/", b"Ldalvik/", b"Lcom/android/", b"Lcom/google/android/", b"Lcom/hkmc/", b"Lcom/daudio/", b"Lcom/tcc/", b"Lcom/broadcom/bt/",
        b"Lcom/ev6/cpwl/", b"Lkr/danpung/", b"Lcom/mnsoft/", b"Lcom/nemesis/", b"Lkr/danpung/control/",
    ];
    PRE.iter().any(|p| sw(s, p))
}

const KNOWN: &[u8] = b"com.google.android.projection.sink com.daudio.app.dipo com.tcc.iap2server com.daudio.app.phoneprojection com.mnsoft.navi com.nemesis.manager com.android.bluetooth com.android.btsettings kr.danpung.manager kr.danpung.control system_server";

fn known_process(s: &[u8]) -> B {
    if in_list(KNOWN, s) { s.to_vec() } else { b"<other-process>".to_vec() }
}

fn module_path(s: &[u8]) -> bool {
    if s.len() > 180 || gm(s, b"*[!A-Za-z0-9_./+-]*") || has(s, b"..") || has_d9(s) || has_vin(s) {
        return false;
    }
    gm(s, b"/system/lib/lib*.so")
        || gm(s, b"/vendor/lib/lib*.so")
        || gm(s, b"/system/lib/hw/*.so")
        || gm(s, b"/vendor/lib/hw/*.so")
        || crate::is_one_of(s, &[b"/system/bin/app_process", b"/system/bin/app_process.real", b"/system/bin/linker"])
}

fn signal_name(s: &[u8]) -> bool {
    crate::is_one_of(s, &[
        b"SIGSEGV",
        b"SIGABRT",
        b"SIGBUS",
        b"SIGILL",
        b"SIGFPE",
        b"SIGTRAP",
        b"SIGKILL",
        b"SIGSYS",
    ])
}

fn display_uint(n: &[u8], limit: &[u8]) -> bool {
    if !(n == b"0" || (n.first().is_some_and(|c| (b'1'..=b'9').contains(c)) && digits(n))) {
        return false;
    }
    n.len() < limit.len() || (n.len() == limit.len() && n <= limit)
}

/// `display_diag`: 검증된 본문(`DISPLAY_DIAG`).
fn display_diag(tag: &[u8], level: &[u8], body: &[u8]) -> Option<B> {
    let mut b: &[u8] = body;
    match (tag, level) {
        (b"TccCarPlay", [b'V' | b'D' | b'I' | b'W' | b'E' | b'F']) => {
            b = trim_end(chop(trim_start(b), b"[AirPlay] "));
        }
        (b"DanpungLane", b"I") => {
            if gm(
                b,
                b"[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9] [0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9] t=+([0-9]) up=+([0-9]) src=aa aacompact *",
            ) {
                b = after(b, b" src=aa ");
            }
        }
        (b"DanpungTheme", b"I") => {}
        _ => return None,
    }
    if !canon(b) {
        return None;
    }
    let w = words(b);
    let j = cat(&[tag, b"/", b]);
    if (w.len() == 6
        && gm(&j, b"DanpungTheme/cpuisync v=1 seq=* cmd=19 ui=@(-1|[0-9]|99) map=@(-1|[0-9]|99)"))
        || (w.len() == 7
            && gm(&j, b"DanpungTheme/cpuisync v=1 seq=* cmd=19 ui=@(-1|[0-9]|99) map=@(-1|[0-9]|99) pref=@([0-2]|9|99)"))
    {
        let seq = chop(w.get(2).copied().unwrap_or_default(), b"seq=");
        if seq == b"0" || !display_uint(seq, b"2147483647") {
            return None;
        }
    } else if gm(&j, b"DanpungLane/aacompact v=1 seq=* vid=* reg=* surf=* dpi=*") {
        if w.len() != 7 {
            return None;
        }
        let seq = chop(w.get(2).copied().unwrap_or_default(), b"seq=");
        if seq == b"0" || !display_uint(seq, b"99999999") {
            return None;
        }
        for (i, k) in [(3usize, &b"vid="[..]), (4, b"reg="), (5, b"surf=")] {
            let d = chop(w.get(i).copied().unwrap_or_default(), k);
            if !has(d, b"x") || !display_uint(before_last(d, b"x"), b"65535") || !display_uint(after(d, b"x"), b"65535") {
                return None;
            }
        }
        if !display_uint(chop(w.get(6).copied().unwrap_or_default(), b"dpi="), b"65535") {
            return None;
        }
    } else if gm(
        &j,
        b"TccCarPlay/### danpung-info-appear night=@(-1|[01]) set=[0-2] stock_nm=@(-10|-1|[01]|[1-8][0-9]|99) stock_ad=@(-10|-1|[01]|[1-8][0-9]|99)",
    ) {
    } else if gm(&j, b"TccCarPlay/### danpung-appearance target=[0-3] mode=[01] setting=[0-2] serial=* status=*") {
        if w.len() != 7 {
            return None;
        }
        let seq = chop(w.get(5).copied().unwrap_or_default(), b"serial=");
        if seq == b"0" || !display_uint(seq, b"134217727") {
            return None;
        }
        let st = chop(w.get(6).copied().unwrap_or_default(), b"status=");
        let ok = if st == b"-0" {
            false
        } else if let Some(n) = st.strip_prefix(b"-") {
            display_uint(n, b"2147483648")
        } else {
            display_uint(st, b"2147483647")
        };
        if !ok {
            return None;
        }
    } else {
        return None;
    }
    Some(b.to_vec())
}

/// `diag_list`(IFS=,).
fn diag_list(list: &[u8], max_items: usize, max_value: i32) -> bool {
    if list == b"-" {
        return true;
    }
    if list.is_empty() || sw(list, b",") || ew(list, b",") || has(list, b",,") || list.iter().any(|&c| !(c.is_ascii_digit() || c == b',')) {
        return false;
    }
    let mut n = 0usize;
    for item in list.split(|&c| c == b',') {
        if !diag_int(item, 0, max_value) {
            return false;
        }
        n += 1;
        if n > max_items {
            return false;
        }
    }
    true
}

fn diag_tags(tags: &[u8]) -> bool {
    if tags == b"-" {
        return true;
    }
    if tags.is_empty() || sw(tags, b",") || ew(tags, b",") || has(tags, b",,") || tags.iter().any(|&c| !(c.is_ascii_digit() || c == b',' || c == b'.')) {
        return false;
    }
    let mut n = 0usize;
    for t in tags.split(|&c| c == b',') {
        if sw(t, b".") || ew(t, b".") || has(t, b"..") {
            return false;
        }
        let mut parts = t.split(|&c| c == b'.');
        let (Some(a), Some(b), Some(c), Some(d), None) =
            (parts.next(), parts.next(), parts.next(), parts.next(), parts.next()) else { return false };
        if !(diag_int(a, 0, 3) && diag_int(b, 1, 65536) && diag_int(c, 0, 5) && diag_int(d, 1, 8192)) {
            return false;
        }
        n += 1;
        if n > 32 {
            return false;
        }
    }
    true
}

/// `key=value` 고정 순서 단어 열을 키별 검사기로 본다.
fn keyed<'a, 'b>(
    mut row: impl Iterator<Item = &'a [u8]>,
    keys: impl IntoIterator<Item = &'b [u8]>,
    mut check: impl FnMut(&[u8], &[u8]) -> bool,
) -> bool {
    for key in keys {
        let Some(tok) = row.next() else { return false };
        if before(tok, b"=") != key || !check(key, after(tok, b"=")) {
            return false;
        }
    }
    row.next().is_none()
}

fn nav_diag_ok(body: &[u8]) -> bool {
    let body = match body.split_last_chunk::<9>() {
        Some((row, b" evnext=0" | b" evnext=1" | b" evnext=2")) => row,
        _ => body,
    };
    const KEYS: [&[u8]; 25] = [
        b"v", b"seq", b"kind", b"bytes", b"scan", b"parse", b"level", b"fields", b"steps", b"lanes", b"dirs", b"shapes", b"recfields", b"unknown",
        b"overflow", b"tagcap", b"tags", b"psteps", b"planes", b"pdirs", b"prec", b"selected", b"frame", b"gate", b"output",
    ];
    keyed(tokens(body), KEYS.iter().copied(), |k, v| match k {
        b"v" => v == b"1",
        b"seq" => diag_int(v, 0, 99999999),
        b"kind" => matches!(v, b"0" | b"32774" | b"32775"),
        b"bytes" => diag_int(v, 0, 16384),
        b"scan" => diag_int(v, 1, 4),
        b"parse" => matches!(v, b"-1" | b"0" | b"2" | b"3"),
        b"level" => diag_int(v, -1, 3),
        b"lanes" => diag_list(v, 64, 65535),
        part if part == b"planes" => diag_list(v, 64, 16),
        b"tags" => diag_tags(v),
        part if part == b"overflow" || part == b"tagcap" => diag_int(v, 0, 1),
        part if part == b"psteps" => diag_int(v, 0, 64),
        part if part == b"selected" => diag_int(v, -1, 63),
        b"frame" => diag_int(v, 0, 4),
        b"gate" => diag_int(v, 0, 2),
        part if part == b"output" => diag_int(v, 0, 3),
        b"dirs" | b"pdirs" | b"prec" => diag_int(v, 0, 16384),
        _ => diag_int(v, 0, 8192),
    })
}

fn nav_legacy_ok(body: &[u8]) -> bool {
    let mut legacy = tokens(body);
    if legacy.next() == Some(b"v=1") {
        let Some(seq) = legacy.next() else { return false };
        return before(seq, b"=") == b"seq" && diag_int(after(seq, b"="), 0, 99999999)
            && legacy.next() == Some(b"suppressed=1") && legacy.next().is_none();
    }
    const KEYS: [&[u8]; 11] = [b"v", b"seq", b"status", b"reason", b"lanes", b"dirs", b"preferred", b"recommended", b"ambiguous", b"selected", b"output"];
    keyed(tokens(body), KEYS.iter().copied(), |k, v| match k {
        b"v" => v == b"2",
        b"seq" => diag_int(v, 0, 99999999),
        part if part == b"status" => diag_int(v, 0, 2),
        part if part == b"reason" => diag_int(v, 0, 9),
        b"dirs" => diag_int(v, 0, 24),
        part if part == b"selected" => diag_int(v, 0, 1),
        part if part == b"output" => diag_int(v, 0, 3),
        _ => diag_int(v, 0, 8),
    })
}

fn nav_main_ok(body: &[u8]) -> bool {
    const KEYS: [&[u8]; 10] = [b"v", b"seq", b"kind", b"type", b"primary", b"event", b"side", b"scope", b"decision", b"meters"];
    keyed(tokens(body), KEYS.iter().copied(), |k, v| match k {
        b"v" => v == b"1",
        b"seq" => diag_int(v, 0, 99999999),
        b"kind" => diag_int(v, 0, 65535),
        b"type" => diag_int(v, 0, 65536),
        part if part == b"primary" => diag_int(v, -1, 63),
        b"event" => diag_int(v, -1, 255),
        b"side" => diag_int(v, 0, 255),
        b"scope" => diag_int(v, 0, 1),
        part if part == b"decision" => diag_int(v, 0, 12),
        _ => diag_int(v, -1, 10000000),
    })
}

/// `cp_diag_line`의 단계별 키 검사(셸 case 순서 그대로).
fn cpd(stage: &[u8], k: &[u8], v: &[u8]) -> bool {
    let s = num(stage);
    let r = |lo, hi| ranged(v, lo, hi);
    let d = |lo, hi| diag_int(v, lo, hi);
    match (s, k) {
        (1, b"event") => d(1, 2),
        (1, b"value" | b"slots" | b"result") | (6, b"gate") => d(-1, 1),
        (1, b"ids") => matches!(v, b"-1" | b"0" | b"3"),
        (1, b"limit") => matches!(v, b"-1" | b"0" | b"64"),
        (2, b"boundary") => d(1, 3),
        (2, b"code") => v == b"122",
        (2, b"object") => d(0, 3),
        (2, b"ready") => d(-1, 15),
        (3, _) => d(1, 8),
        (4, b"lanes") | (5, b"angles" | b"highlights") => d(-1, 65535),
        (4, _) => d(0, 65535),
        (5, b"index") => d(0, 15),
        (5, b"status") => d(-1, 3),
        (6, b"lanes") => d(0, 16),
        (6, _) => d(0, 48),
        (7 | 8, b"msgs") => d(1, 99999999),
        (7, b"items") | (8, b"linked") | (9, b"of") => d(0, 65535),
        (7, part) if crate::is_one_of(part, &[b"fresh", b"failed"]) => d(0, 31),
        (8, b"failed") => d(0, 3),
        (7, b"state") => d(-1, 255),
        (7, part) if crate::is_one_of(part, &[b"visible", b"shown"]) => d(-1, 1),
        (7, b"index" | b"total") | (8, b"item1" | b"first") | (9, b"id") => d(-1, 65535),
        (9, b"idx") => d(0, 15),
        (9, b"kind") => d(-1, 1),
        (10, b"recv") => d(-1, 65536),
        (10, part) if crate::is_one_of(part, &[b"bound", b"cur", b"uid", b"ulen"]) => d(-1, 65535),
        (10, part) if crate::is_one_of(part, &[b"stored", b"lanes"]) => d(0, 8),
        (10, b"act") => d(0, 10),
        (10, b"why") => d(0, 15),
        (10, b"unk") => d(0, 65535),
        (10, b"wid") => d(0, 7),
        (11, b"index") => d(0, 15),
        (11, part) if crate::is_one_of(part, &[b"st", b"pos"]) => d(-1, 65535),
        (11, part) if crate::is_one_of(part, &[b"na", b"nh"]) => d(0, 3),
        (11, [b'a' | b'h', _]) => r(-32768, 32767),
        (11, b"ok") | (13, b"vok") => d(0, 1),
        (12 | 13, b"msg") => d(1, 4) && v != b"3",
        (12, part) if crate::is_one_of(part, &[b"n", b"hi"]) => d(0, 256),
        (12, part) if crate::is_one_of(part, &[b"ids", b"tint", b"tstr", b"tbyt", b"toth"]) => r(0, 2147483647),
        (12, b"hid") | (13, b"id" | b"cnt" | b"len") => d(-1, 65535),
        (12, b"rep") => d(1, 99999999),
        (12, b"chg") => d(0, 65535),
        (13, b"type") => d(-1, 255),
        (13, b"v0") => r(-99999999, 99999999),
        (14, part) if crate::is_one_of(part, &[b"comp", b"index", b"count"]) => d(-1, 65535),
        (14, b"state") => d(-1, 255),
        (14, part) if crate::is_one_of(part, &[b"rem", b"m"]) => d(-1, 99999999),
        (14, b"derived") => d(0, 1),
        (15, part) if crate::is_one_of(part, &[b"comp", b"index", b"in"]) => d(-1, 65535),
        (15, b"out") => d(0, 65535),
        (15, b"kind") => d(0, 5),
        (15, b"why") => d(0, 4),
        (16, b"recv") => d(-1, 65535),
        (16, b"ok") => d(0, 1),
        (17, b"shape") => d(0, 4),
        (18, _) => v == b"1",
        (16 | 17, b"lanes") => d(0, 8),
        (16 | 17, _) => d(0, 255),
        _ => true,
    }
}

fn cp_diag_ok(body: &[u8]) -> bool {
    let mut row = tokens(body);
    let (Some(b"v=1"), Some(seq), Some(slot)) = (row.next(), row.next(), row.next()) else {
        return false;
    };
    if before(seq, b"=") != b"seq" || !diag_int(after(seq, b"="), 1, 99999999)
        || before(slot, b"=") != b"stage" {
        return false;
    }
    let stage = after(slot, b"=");
    let keys: &[u8] = match stage {
        b"1" => b"event value ids limit slots result",
        b"2" => b"boundary code object ready",
        b"3" => b"at reason",
        b"4" => b"items matches lanes",
        b"5" => b"index status angles highlights",
        b"6" => b"lanes directions recommended gate",
        b"7" => b"msgs items fresh failed state visible index total shown",
        b"8" => b"msgs item1 linked failed first",
        b"9" => b"idx of kind id",
        b"10" => b"recv bound cur stored lanes act why unk uid ulen wid",
        b"11" => b"index st pos na a0 a1 a2 nh h0 h1 h2 ok",
        b"12" => b"msg n ids tint tstr tbyt toth hi hid rep chg",
        b"13" => b"msg id type cnt len v0 vok",
        b"14" => b"comp index count state rem m derived",
        b"15" => b"comp index kind in out why",
        b"16" => b"recv lanes off good pref marked overlap ok",
        b"17" => b"shape lanes off good pref",
        b"18" => b"active item2",
        _ => return false,
    };
    keyed(row, tokens(keys), |k, v| cpd(stage, k, v))
}

fn switch_diag_ok(body: &[u8]) -> bool {
    const KEYS: [&[u8]; 11] = [b"v", b"seq", b"event", b"gen", b"target", b"phase", b"status", b"attempt", b"confirmed", b"queued", b"result"];
    keyed(tokens(body), KEYS.iter().copied(), |k, v| match k {
        b"v" => v == b"1",
        b"seq" => diag_int(v, 1, 99999999),
        b"event" => diag_int(v, 1, 8),
        b"gen" => diag_int(v, 0, 99999999),
        part if part == b"target" => diag_int(v, 0, 2),
        b"phase" => diag_int(v, 0, 6),
        part if part == b"status" => diag_int(v, -1, 4),
        part if part == b"attempt" => diag_int(v, 0, 20),
        part if part == b"confirmed" || part == b"queued" => diag_int(v, 0, 1),
        _ => diag_int(v, 0, 15),
    })
}

fn guide_tuple(v: &[u8]) -> bool {
    if !sw(v, b"1;") || v.len() > 80 {
        return false;
    }
    let mut n = 0usize;
    for f in v.split(|&c| c == b';') {
        if n >= 12 {
            return false;
        }
        let f = chop(f, b"-");
        if !digits(f) || (f.len() > 1 && f.first() == Some(&b'0')) || f.len() > GUIDE_WIDTH.get(n).copied().unwrap_or(0) {
            return false;
        }
        n += 1;
    }
    n == 12
}

fn log_int(v: &[u8]) -> bool {
    if v == b"-" {
        return true;
    }
    let d = chop(v, b"-");
    digits(d) && !(d.len() > 1 && d.first() == Some(&b'0'))
}

/// `byte_list`·`arrow_list`·`frame_other`·`remain_value`의 공통 쉼표 순회(`_v="$1,"`).
fn comma_fields(v: &[u8], mut each: impl FnMut(&[u8]) -> bool) -> Option<usize> {
    let mut n = 0usize;
    for f in v.split(|&c| c == b',') {
        if !each(f) {
            return None;
        }
        n += 1;
    }
    Some(n)
}

fn hex2(f: &[u8]) -> bool {
    matches!(f.len(), 1 | 2) && f.iter().all(|&c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}

fn byte_list(v: &[u8]) -> bool {
    v.is_empty() || comma_fields(v, hex2).is_some_and(|n| n <= 8)
}

fn arrow_list(v: &[u8]) -> bool {
    v.is_empty()
        || comma_fields(v, |f| {
            let p: Vec<&[u8]> = f.split(|&c| c == b'.').collect();
            p.len() == 3 && p.iter().all(|x| hex2(x))
        })
        .is_some_and(|n| n <= 8)
}

fn frame_other(v: &[u8]) -> bool {
    v == b"-"
        || comma_fields(v, |f| {
            let (a, b) = (before(f, b":"), after(f, b":"));
            has(f, b":") && (1..=3).contains(&a.len()) && digits(a) && hex2(b)
        })
        .is_some()
}

fn remain_value(v: &[u8]) -> bool {
    v == b"off"
        || comma_fields(v, |f| {
            !f.is_empty() && f.len() <= 5 && f.iter().all(|&c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c)) && !(f.len() > 1 && f.first() == Some(&b'0'))
        }) == Some(4)
}

const SRC_VALUES: &[u8] = b"aa cp stocknavi phone stock both auto none unknown AA CP N L P S T V R U pass drop skip skip-superseded hold clear reclaim block allow on off ok denied cont pair pair-new noproj enter-window reanchor new keep settle short-reuse deferred send lane hl error nomatch match far empty gated recent early epoch gate-off noclass nohint old pending-direction first jump class noflip starve nofresh end resend restore reattach-same reattach-epoch 0 1 2 3 4 5 6 7 8 9 -";
const OWN_WORDS: &[u8] = b"session turn dist replay flip tick turnstat anchor arm disarm epoch resend same-frame rich snapshot short-reuse guide lost:";
const INT_KEYS: &[u8] = b"pid uid m mode len n n_L n_N side ang num seq arm armed_s ad ah d dfar dnear k unit ls lc ld flips drops replays attr_cont attr_none attr_pair repeat ev lanes step primary generation epoch age";
const OWN_REJECT: &[u8] = b"navdiag navlane navlegacy navmain navhold navfilter cpdiag switchdiag ppstate ppowner systemevent";
const OWN_REJECT2: &[u8] = b"tbtout arwin cplabel hudtrap trapbar barresult hudturn hudpe hudsub2c hudremain hudint hudjv btdev navproto aaversion aaraw aakind aasink aaav aabuf aapark aagal aasdp navinit navstart navsession connmask connstatus connselect conncancel conntable switchother cpstop callsub callkey callstock nowsub sppin sppstate sppcheck ppdev connfront connhold connend connattach aaver aarail aaclim cptheme cpsess cplayout cpreq themegate aaside aactl aaaudio stockrestore";

fn in_list(list: &[u8], w: &[u8]) -> bool {
    list_pos(list, b' ', w).is_some()
}

/// 구분자로 나눈 목록에서 w의 위치.
fn list_pos(list: &[u8], sep: u8, w: &[u8]) -> Option<usize> {
    list.split(|&c| c == sep).position(|x| x == w)
}

/// `_classified` 상태와 셸 전역 대응값.
pub struct BasicFilter {
    memory: Option<Box<super::recent::Primary>>,
    aa_tcp: aa_tcp::Monitor,
    aa_timing: aa_timing::Monitor,
    projection_net: projection_net::Monitor,
    dir: PathBuf,
    g: Gate,
    replay: Option<[Gate; 2]>,
    live_row: bool,
    nav: Nav,
    reattach: bool,
    reattach_day: B,
    skipped: i32,
    last_stamp: B,
    last_lines: i32,
    masked: bool,
    sync_at: i32,
    crash_syncs: i32,
    input: i32,
    accepted: i32,
    rejected: i32,
    oversize: i32,
    redacted: i32,
    reject_tag: [i32; 26],
    nav_accepted: i32,
    nav_bytes: i32,
    nav_drop: i32,
    nav_drop_bytes: i32,
    nav_rotations: i32,
    event_accepted: i32,
    event_bytes: i32,
    event_drop: i32,
    event_drop_bytes: i32,
    event_rotations: i32,
    head_lines: i32,
    head_bytes: i32,
    head_closed: i32,
    head_first: B,
    head_last: B,
    head_seen: [B; 3],
    head_pattern: B,
    head_sig_dropped: i32,
    head_taken: bool,
    audio_drop: bool,
    audio_suppressed: i32,
    audio_ten: i32,
    poor_drop: i32,
    live_dirty: bool,
    system_accepted: i32,
    patdiag_trailing: i32,
    iap2_5204: i32,
    iap2_other: i32,
    iap2_suppressed: i32,
    iap2_at: B,
    iap2_sec: i32,
    iap2_len: [i32; 4],
    iap2_class: [i32; 4],
    hud_min: B,
    hud_in_min: i32,
    hud_dropped: i32,
    hud_drop: bool,
    media_drop: bool,
    media_v3_min: B,
    media_v3_unchanged: i32,
    btdev: Vec<(B, i32)>,
    btdev_async: std::sync::Arc<std::sync::Mutex<Vec<(B, i32)>>>,
    btdev_busy: std::sync::Arc<std::sync::atomic::AtomicBool>,
    btdev_asks: i32,
    btdev_fails: i32,
    btdev_unanswered: i32,
    btdev_fail_at: i32,
    extra: B,
    out: B,
    line_buf: B,
    stream_lines: [i32; 12],
    stream_bytes: [i32; 12],
    stream_first: [B; 12],
    stream_last: [B; 12],
    cp_boot_seq: i32,
    cp_boot_start: i32,
    cp_boot_date: B,
    cp_boot_port: i32,
    cp_boot_tcp: i32,
    cp_boot_tables: i32,
    cp_boot_sampled: i32,
    cp_boot_seen: i32,
    cp_boot_prev_fail: i32,
    cp_boot_tx: i32,
    cp_boot_last_tx: i32,
    cpl_gen: i32,
    cpl_active: i32,
    cpl_origin: i32,
    cpl_last: i32,
    cpl_min: B,
    cpl_rows: i32,
    cpl_fault: B,
    cpl_count: [i32; 21],
    cpl_first: [B; 21],
    cpl_end: [B; 21],
    cpl_ms: i32,
    cp_route_first: i32,
    cpl_line: B,
    cpl_native: B,
    cpl_msg: B,
    dipo_active: B,
    dipo_wireless: B,
    aabt_n: i32,
    aabt_start: i32,
    audio_cap_at: [B; 4],
    audio_cap_n: [i32; 4],
    audio_at: Vec<B>,
    audio_val: Vec<B>,
    gal_drop_channel: i32,
    gal_drop_type: i32,
    gal_run_val: [B; 3],
    gal_run_n: [i32; 3],
    gal_run_at: [i32; 3],
    live_at: i32,
    live_now: bool,
    live_index: usize,
    live_nav: i32,
    live_nonzero: i32,
    live_last_nonzero: B,
    live_navdiag: B,
    live_main: B,
    live_tbt: B,
    fresh_tbt: bool,
    live_session: B,
    live_proto: B,
    live_init: B,
    live_n: B,
    live_m: B,
    live_cp: [B; 7],
    cp_probe: super::cp_probe::Probe,
    live_conn: [B; 16],
    live_gpm: B,
    live_gpmmode: B,
    live_dipo: B,
    live_dipowl: B,
    near_at: i32,
    audio_want_at: i32,
}

fn dash() -> B {
    b"-".to_vec()
}

fn none() -> B {
    b"none".to_vec()
}

// A classified line never borrows the previous output. Keep its capacity
// across rows, including the fast stream of numeric projection diagnostics.
fn fill_parts(out: &mut B, parts: &[&[u8]]) {
    out.clear();
    out.reserve(parts.iter().map(|part| part.len()).sum());
    for part in parts {
        out.extend_from_slice(part);
    }
}

impl BasicFilter {
    pub fn open(dir: &Path, start: &Start) -> Result<Self, i32> {
        use std::os::unix::ffi::OsStrExt;
        let d = dir.as_os_str().as_bytes();
        if !sw(d, b"/") || has(d, b"..") || d.contains(&b'\n') {
            return Err(64);
        }
        if !super::shared::is_dir(dir) || is_link(dir) {
            return Err(64);
        }
        for name in [
            "navlog.txt", "navlog.txt.1", "navlog.txt.2", "navlog.txt.3", "navlog.txt.4", "navlog.txt.5", "navlog.txt.6", "navlog.txt.7", "events.txt",
            "events.txt.1", "events.txt.2", "events.txt.3", "events-first.txt", "filter.stats", "filter.stats.tmp", "filter.done", "filter.done.tmp",
            "live.kv", "live.kv.tmp", "near", "near.tmp", "audiowant", "audiowant.tmp",
        ] {
            let p = dir.join(name);
            if super::shared::exists(&p) || is_link(&p) {
                return Err(64);
            }
        }
        let mut f = Self::state(dir);
        let skip_arg = start.skip.as_slice();
        f.g.token = start.epoch.clone();
        f.g.left = i32::from(start.markers);
        f.g.floor = before(skip_arg, b"|").to_vec();
        if !f.g.token.is_empty() {
            f.g.epoch_start();
        } else if !skip_arg.is_empty() {
            f.g.s_stamp = before(skip_arg, b"|").to_vec();
            let left = after_last(skip_arg, b"|");
            if stamp_shape(&f.g.s_stamp) {
                f.g.s_left = if digits(left) { num(left) } else { 0 };
                f.g.s_floor_day = before(&f.g.s_stamp, b" ").to_vec();
                let now = wall_now();
                f.g.skip_arm_startup(&now);
            }
        }
        f.g.second = start.epoch2.clone();
        for name in ["navlog.txt", "events.txt", "events-first.txt"] {
            if !write_file(&f.dir.join(name), b"", false) {
                f.stats();
                return Err(74);
            }
        }
        if !f.stats() {
            f.stats();
            return Err(74);
        }
        Ok(f)
    }

    pub(super) fn retrospective() -> Self {
        let mut f = Self::state(Path::new(""));
        f.memory = Some(Box::default());
        f
    }

    pub(super) fn append_pre_stop(&self, text: &mut String) {
        self.aa_timing.append_pre_stop(text);
    }

    pub(super) fn into_rows(self) -> Option<Box<super::recent::Primary>> {
        self.memory
    }

    pub(super) fn state(dir:&Path)->Self {
        Self {
            memory: None,
            aa_tcp: aa_tcp::Monitor::default(),
            aa_timing: aa_timing::Monitor::default(),
            projection_net: projection_net::Monitor::default(),
            dir: dir.to_path_buf(),
            g: Gate::default(),
            replay: None,
            live_row: true,
            nav: Nav::default(),
            reattach: false,
            reattach_day: B::new(),
            skipped: 0,
            last_stamp: none(),
            last_lines: 0,
            masked: false,
            sync_at: -5,
            crash_syncs: 0,
            input: 0,
            accepted: 0,
            rejected: 0,
            oversize: 0,
            redacted: 0,
            reject_tag: [0; 26],
            nav_accepted: 0,
            nav_bytes: 0,
            nav_drop: 0,
            nav_drop_bytes: 0,
            nav_rotations: 0,
            event_accepted: 0,
            event_bytes: 0,
            event_drop: 0,
            event_drop_bytes: 0,
            event_rotations: 0,
            head_lines: 0,
            head_bytes: 0,
            head_closed: 0,
            head_first: none(),
            head_last: none(),
            head_seen: [b" ".to_vec(), b" ".to_vec(), b" ".to_vec()],
            head_pattern: B::new(),
            head_sig_dropped: 0,
            head_taken: false,
            audio_drop: false,
            audio_suppressed: 0,
            audio_ten: -100,
            poor_drop: 0,
            live_dirty: false,
            system_accepted: 0,
            patdiag_trailing: 0,
            iap2_5204: 0,
            iap2_other: 0,
            iap2_suppressed: 0,
            iap2_at: none(),
            iap2_sec: 0,
            iap2_len: [0; 4],
            iap2_class: [0; 4],
            hud_min: B::new(),
            hud_in_min: 0,
            hud_dropped: 0,
            hud_drop: false,
            media_drop: false,
            media_v3_min: B::new(),
            media_v3_unchanged: 0,
            btdev: Vec::new(),
            btdev_async: std::sync::Arc::new(std::sync::Mutex::new(Vec::new())),
            btdev_busy: std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false)),
            btdev_asks: 0,
            btdev_fails: 0,
            btdev_unanswered: 0,
            btdev_fail_at: 0,
            extra: B::new(),
            out: B::new(),
            line_buf: B::new(),
            stream_lines: [0; 12],
            stream_bytes: [0; 12],
            stream_first: std::array::from_fn(|_| none()),
            stream_last: std::array::from_fn(|_| none()),
            cp_boot_seq: 0,
            cp_boot_start: -1,
            cp_boot_date: B::new(),
            cp_boot_port: 0,
            cp_boot_tcp: 0,
            cp_boot_tables: 0,
            cp_boot_sampled: 0,
            cp_boot_seen: 0,
            cp_boot_prev_fail: 0,
            cp_boot_tx: 0,
            cp_boot_last_tx: -1,
            cpl_gen: 0,
            cpl_active: 0,
            cpl_origin: -1,
            cpl_last: 0,
            cpl_min: B::new(),
            cpl_rows: 0,
            cpl_fault: dash(),
            cpl_count: [0; 21],
            cpl_first: std::array::from_fn(|_| B::new()),
            cpl_end: std::array::from_fn(|_| B::new()),
            cpl_ms: 0,
            cp_route_first: 0,
            cpl_line: B::new(),
            cpl_native: B::new(),
            cpl_msg: B::new(),
            dipo_active: dash(),
            dipo_wireless: dash(),
            aabt_n: 0,
            aabt_start: -1,
            audio_cap_at: std::array::from_fn(|_| none()),
            audio_cap_n: [0; 4],
            audio_at: vec![B::new(); 40],
            audio_val: vec![B::new(); 40],
            gal_drop_channel: 0,
            gal_drop_type: 0,
            gal_run_val: std::array::from_fn(|_| none()),
            gal_run_n: [0; 3],
            gal_run_at: [-100; 3],
            live_at: -1,
            live_now: false,
            live_index: 0,
            live_nav: 0,
            live_nonzero: 0,
            live_last_nonzero: none(),
            live_navdiag: dash(),
            live_main: dash(),
            live_tbt: dash(),
            fresh_tbt: false,
            live_session: dash(),
            live_proto: dash(),
            live_init: dash(),
            live_n: b"0".to_vec(),
            live_m: b"0".to_vec(),
            live_cp: std::array::from_fn(|_| dash()),
            cp_probe: super::cp_probe::Probe::default(),
            live_conn: std::array::from_fn(|_| dash()),
            live_gpm: dash(),
            live_gpmmode: dash(),
            live_dipo: dash(),
            live_dipowl: dash(),
            near_at: -5,
            audio_want_at: -5,
        }
    }

    // The detail stream admits these tags at every priority. Use the same
    // bounded schema as the basic stream rather than retaining free text.
    pub(super) fn projection_text(&mut self, tag: &[u8], msg: &[u8]) -> Option<&[u8]> {
        let mut l = Ln { level: b"I", tag, msg, ..Ln::default() };
        self.out.clear();
        if self.classify(&mut l) {
            Some(self.out.as_slice())
        } else {
            None
        }
    }

    fn p(&self, name: &str) -> PathBuf {
        self.dir.join(name)
    }

    fn tag_index(tag: &[u8]) -> usize {
        REJECT_TAGS.iter().position(|t| !t.is_empty() && *t == tag).unwrap_or(16)
    }

    fn reject(&mut self, tag: &[u8]) {
        let i = Self::tag_index(tag);
        if let Some(n) = self.reject_tag.get_mut(i) {
            *n += 1;
        }
    }

    /// `stats`: `filter.stats` version=3.
    fn stats(&mut self) -> bool {
        if is_link(&self.p("filter.stats")) || is_link(&self.p("filter.stats.tmp")) {
            return false;
        }
        let (mut kn, mut knb, mut ke, mut keb) = (0i32, 0i32, 0i32, 0i32);
        let (mut nf, mut ef) = (none(), none());
        for i in (0..8).rev() {
            kn += self.stream_lines[i];
            knb += self.stream_bytes[i];
            if nf == b"none" && self.stream_lines[i] > 0 {
                nf = self.stream_first[i].clone();
            }
        }
        for i in (8..12).rev() {
            ke += self.stream_lines[i];
            keb += self.stream_bytes[i];
            if ef == b"none" && self.stream_lines[i] > 0 {
                ef = self.stream_first[i].clone();
            }
        }
        let (ut, st) = cpu_times();
        let mut s = B::with_capacity(2400);
        ks(&mut s, "version", b"3");
        kvn(&mut s, "input_lines", self.input);
        kvn(&mut s, "accepted_lines", self.accepted);
        kvn(&mut s, "rejected_lines", self.rejected);
        kvn(&mut s, "oversized_lines", self.oversize);
        kvn(&mut s, "redacted_lines", self.redacted);
        kvn(&mut s, "skipped_lines", self.skipped);
        ks(&mut s, "last_stamp", &self.last_stamp);
        kvn(&mut s, "last_stamp_lines", self.last_lines);
        ks(&mut s, "filter_utime", &ut);
        ks(&mut s, "filter_stime", &st);
        kvn(&mut s, "crash_syncs", self.crash_syncs);
        kvn(&mut s, "nav_accepted_lines", self.nav_accepted);
        kvn(&mut s, "nav_accepted_bytes", self.nav_bytes);
        kvn(&mut s, "nav_retained_lines", kn);
        kvn(&mut s, "nav_retained_bytes", knb);
        kvn(&mut s, "nav_discarded_lines", self.nav_drop);
        kvn(&mut s, "nav_discarded_bytes", self.nav_drop_bytes);
        kvn(&mut s, "nav_rotations", self.nav_rotations);
        ks(&mut s, "nav_first_retained", &nf);
        ks(&mut s, "nav_last_retained", &self.stream_last[0]);
        kvn(&mut s, "nav_chunk_line_limit", NAV_LINE_CAP);
        kvn(&mut s, "nav_chunk_byte_limit", NAV_BYTE_CAP);
        ks(&mut s, "nav_file_limit", b"8");
        kvn(&mut s, "event_accepted_lines", self.event_accepted);
        kvn(&mut s, "event_accepted_bytes", self.event_bytes);
        kvn(&mut s, "event_retained_lines", ke);
        kvn(&mut s, "event_retained_bytes", keb);
        kvn(&mut s, "event_discarded_lines", self.event_drop);
        kvn(&mut s, "event_discarded_bytes", self.event_drop_bytes);
        kvn(&mut s, "event_rotations", self.event_rotations);
        ks(&mut s, "event_first_retained", &ef);
        ks(&mut s, "event_last_retained", &self.stream_last[8]);
        kvn(&mut s, "event_chunk_line_limit", EVENT_LINE_CAP);
        kvn(&mut s, "event_chunk_byte_limit", EVENT_BYTE_CAP);
        ks(&mut s, "event_file_limit", b"4");
        kvn(&mut s, "event_first_lines", self.head_lines);
        kvn(&mut s, "event_first_bytes", self.head_bytes);
        kvn(&mut s, "event_first_limit_reached", self.head_closed);
        ks(&mut s, "event_first_first", &self.head_first);
        ks(&mut s, "event_first_last", &self.head_last);
        ks(&mut s, "event_first_line_limit", b"256");
        ks(&mut s, "event_first_byte_limit", b"524288");
        kvn(&mut s, "event_first_repeat_dropped", self.head_sig_dropped);
        kvn(&mut s, "system_event_lines", self.system_accepted);
        kvn(&mut s, "hud_budget_per_minute", HUD_PER_MIN);
        kvn(&mut s, "hud_budget_dropped_lines", self.hud_dropped);
        kvn(&mut s, "btdev_count", self.btdev.len() as i32);
        kvn(&mut s, "btdev_ask_count", self.btdev_asks);
        kvn(&mut s, "btdev_unanswered", self.btdev_unanswered);
        kvn(&mut s, "audio_suppressed", self.audio_suppressed);
        self.aa_timing.append(&mut s);
        kvn(&mut s, "iap2_5204", self.iap2_5204);
        kvn(&mut s, "iap2_nomatch_other", self.iap2_other);
        kvn(&mut s, "iap2_suppressed", self.iap2_suppressed);
        kvn(&mut s, "iap2_reject_len_0_31", self.iap2_len[0]);
        kvn(&mut s, "iap2_reject_len_32_63", self.iap2_len[1]);
        kvn(&mut s, "iap2_reject_len_64_127", self.iap2_len[2]);
        kvn(&mut s, "iap2_reject_len_128_up", self.iap2_len[3]);
        kvn(&mut s, "iap2_reject_class_handlemsg", self.iap2_class[0]);
        kvn(&mut s, "iap2_reject_class_control", self.iap2_class[1]);
        kvn(&mut s, "iap2_reject_class_reject", self.iap2_class[2]);
        kvn(&mut s, "iap2_reject_class_other", self.iap2_class[3]);
        kvn(&mut s, "patdiag_trailing_space", self.patdiag_trailing);
        for (i, (t, &count)) in REJECT_TAGS.iter().zip(&self.reject_tag).enumerate() {
            if i == 16 {
                continue;
            }
            let mut k = b"rejected_tag_".to_vec();
            k.extend(t.iter().map(u8::to_ascii_lowercase).filter(|&c| c != b'_'));
            s.extend_from_slice(&k);
            s.push(b'=');
            put(&mut s, count);
            s.push(b'\n');
        }
        s.extend_from_slice(b"rejected_tag_other=");
        put(&mut s, self.reject_tag[16]);
        write_atomic(&self.p("filter.stats.tmp"), &self.p("filter.stats"), &s)
    }

    fn fixed_line(&mut self, marker: &[u8], table: &[u8], body: &[u8], front: &[u8]) -> bool {
        if !fixed_fields(table, body) || marker == b"aactl" && !current_control_fields(body) {
            return false;
        }
        fill_parts(&mut self.out, &[front, marker, b" ", body]);
        true
    }

    fn se(&mut self, d: i32, e: i32, a: i32, b: i32, c: i32) -> bool {
        let o = &mut self.out;
        o.clear();
        o.extend_from_slice(b"systemevent v=1 domain=");
        put(o, d);
        o.extend_from_slice(b" event=");
        put(o, e);
        o.extend_from_slice(b" a=");
        put(o, a);
        o.extend_from_slice(b" b=");
        put(o, b);
        o.extend_from_slice(b" c=");
        put(o, c);
        true
    }

    fn java_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        let rest: &[u8];
        let mut kind: &[u8] = b"exception";
        if let Some(t) = m.strip_prefix(b"FATAL EXCEPTION: ") {
            self.out = if t == b"main" { b"FATAL EXCEPTION: main".to_vec() } else { b"FATAL EXCEPTION: <thread-redacted>".to_vec() };
            return true;
        } else if sw(m, b"Process: ") {
            let w = words(m);
            if !(w.len() == 4 && w[2] == b"PID:" && number(w[3])) {
                return false;
            }
            let p = known_process(chop_end(w[1], b","));
            fill_parts(&mut self.out, &[b"Process: ", &p, b", PID: ", w[3]]);
            return true;
        } else if sw(m, b"at ") || sw(m, b"\tat ") {
            let r = after(m, b"at ");
            let frame = before(r, b"(");
            if frame.len() == r.len() {
                return false;
            }
            let frame: &[u8] = if safe_symbol(frame) { frame } else { b"<symbol-redacted>" };
            let loc = before(after(r, b"("), b")");
            self.out = match loc {
                part if part == b"Native Method" => cat(&[b"at ", frame, b" (Native Method)"]),
                part if part == b"Unknown Source" => cat(&[b"at ", frame, b" (Unknown Source)"]),
                _ if has(loc, b":") => {
                    let n = after_last(loc, b":");
                    if !number(n) {
                        return false;
                    }
                    cat(&[b"at ", frame, b" (source-line ", n, b")"])
                }
                _ => cat(&[b"at ", frame, b" (<source-redacted>)"]),
            };
            return true;
        } else if let Some(t) = m.strip_prefix(b"Caused by: ") {
            rest = t;
            kind = b"Caused by";
        } else if let Some(t) = m.strip_prefix(b"Suppressed: ") {
            rest = t;
            kind = b"Suppressed";
        } else if sw(m, b"... ") {
            let w = words(m);
            if !(w.len() == 3 && number(w[1]) && w[2] == b"more") {
                return false;
            }
            fill_parts(&mut self.out, &[b"... ", w[1], b" more"]);
            return true;
        } else {
            rest = m;
        }
        let class = before(before(rest, b":"), b" ");
        if !(ew(class, b"Exception") || ew(class, b"Error") || ew(class, b"Throwable")) {
            return false;
        }
        let class: &[u8] = if safe_symbol(class) { class } else { b"<exception-class-redacted>" };
        let linkage = crate::is_one_of(class, &[
            b"java.lang.NoSuchMethodError",
            b"java.lang.NoSuchFieldError",
            b"java.lang.NoClassDefFoundError",
            b"java.lang.VerifyError",
            b"java.lang.IllegalAccessError",
            b"java.lang.UnsatisfiedLinkError",
        ]);
        let mut out = cat(&[kind, b": ", class, b" <message-redacted>"]);
        let mut refs = 0;
        for w in tokens(rest) {
            if sw(w, b"length=") || sw(w, b"index=") || sw(w, b"size=") || sw(w, b"offset=") || sw(w, b"capacity=") {
                let k = before(w, b"=");
                let v = chop_end(chop_end(after(w, b"="), b";"), b",");
                if signed_number(v) {
                    out.extend_from_slice(&cat(&[b" ", k, b"=", v]));
                }
            } else if w == b"android.permission.GET_TASKS" {
                out.extend_from_slice(b" permission=android.permission.GET_TASKS");
            } else if linkage && refs < 3 && w != class && safe_symbol(w) {
                out.extend_from_slice(&cat(&[b" ref=", w]));
                refs += 1;
            }
        }
        self.out = out;
        true
    }

    fn libc_line(&mut self, l: &Ln) -> bool {
        let w = words(l.msg);
        if !(w.len() >= 4 && w[0] == b"Fatal" && w[1] == b"signal" && number(w[2]) && w[2].len() <= 2) {
            return false;
        }
        let sig = chop_end(chop_end(chop(w[3], b"("), b","), b")");
        if !signal_name(sig) {
            return false;
        }
        let mut out = cat(&[b"Fatal signal ", w[2], b" (", sig, b")"]);
        let a = w.get(4..).unwrap_or_default();
        let mut addr: &[u8] = b"";
        let mut code: &[u8] = b"";
        if a.len() >= 2 && a[0] == b"at" && hex32(a[1]) {
            addr = a[1];
        }
        for x in a {
            if let Some(c) = x.strip_prefix(b"(code=") {
                code = before(c, b")");
                if !signed_number(code) {
                    code = b"";
                }
            }
        }
        for &[key, value] in a.array_windows::<2>() {
            if key == b"code" {
                let v = chop_end(value, b",");
                if signed_number(v) {
                    code = v;
                }
            }
        }
        for &[key, field, value] in a.array_windows::<3>() {
            if key == b"fault" && field == b"addr" && hex32(value) {
                addr = value;
            }
        }
        if !addr.is_empty() {
            out.extend_from_slice(&cat(&[b" at ", addr]));
        }
        if !code.is_empty() {
            out.extend_from_slice(&cat(&[b" code=", code]));
        }
        self.out = out;
        true
    }

    fn debug_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        let w = words(m);
        if sw(m, b"pid: ") {
            if !(w.len() >= 4 && w[2] == b"tid:") {
                return false;
            }
            let (pid, tid) = (chop_end(w[1], b","), chop_end(w[3], b","));
            if !(number(pid) && number(tid)) {
                return false;
            }
            let p = known_process(before(after(m, b">>> "), b" <<<"));
            fill_parts(&mut self.out, &[b"pid: ", pid, b", tid: ", tid, b", process: ", &p]);
        } else if sw(m, b"signal ") {
            if !(w.len() >= 5 && number(w[1]) && w[1].len() <= 2 && w[3] == b"code") {
                return false;
            }
            let sig = chop_end(chop(w[2], b"("), b"),");
            if !signal_name(sig) {
                return false;
            }
            let code = chop_end(w[4], b",");
            if !signed_number(code) {
                return false;
            }
            let mut out = cat(&[b"signal ", w[1], b" (", sig, b"), code ", code]);
            let mut i = 0;
            while w.len() - i >= 3 {
                if w[i] == b"fault" && w[i + 1] == b"addr" && hex32(w[i + 2]) {
                    out.extend_from_slice(&cat(&[b", fault addr ", w[i + 2]]));
                    break;
                }
                i += 1;
            }
            self.out = out;
        } else if m == b"backtrace:" {
            self.out = b"backtrace:".to_vec();
        } else if sw(m, b"#") {
            if !(w.len() >= 4 && w[1] == b"pc") {
                return false;
            }
            let idx = chop(w[0], b"#");
            if !(number(idx) && idx.len() <= 4 && hex32(w[2]) && module_path(w[3])) {
                return false;
            }
            fill_parts(&mut self.out, &[b"#", idx, b" pc ", w[2], b" ", w[3]]);
        } else {
            return false;
        }
        true
    }

    fn dalvik_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        let mut out: B = if sw(m, b"VFY:") {
            b"VFY: <details-redacted>".to_vec()
        } else if sw(m, b"JNI ERROR") || sw(m, b"JNI WARNING") {
            b"JNI diagnostic: <details-redacted>".to_vec()
        } else if [&b"NoSuchMethodError"[..], b"NoSuchFieldError", b"NoClassDefFoundError", b"VerifyError", b"IllegalAccessError", b"UnsatisfiedLinkError"]
            .iter()
            .any(|k| has(m, k))
            || [&b"Could not find method "[..], b"Unable to resolve ", b"Unable to load ", b"Failed resolving ", b"Rejecting class "]
                .iter()
                .any(|k| sw(m, k))
        {
            b"VM linkage diagnostic: <details-redacted>".to_vec()
        } else {
            return false;
        };
        let mut refs = B::new();
        let mut count = 0;
        for w in tokens(m) {
            if count >= 4 {
                break;
            }
            if safe_symbol(w) {
                refs.push(b' ');
                refs.extend_from_slice(w);
                count += 1;
            }
        }
        if !refs.is_empty() {
            out.extend_from_slice(b" refs:");
            out.extend_from_slice(&refs);
        }
        self.out = out;
        true
    }
}

/// `key=value\n`.
fn ks(s: &mut B, k: &str, v: &[u8]) {
    s.extend_from_slice(k.as_bytes());
    s.push(b'=');
    s.extend_from_slice(v);
    s.push(b'\n');
}

fn kvn(s: &mut B, k: &str, v: i32) {
    s.extend_from_slice(k.as_bytes());
    s.push(b'=');
    put(s, v);
    s.push(b'\n');
}

fn cpu_times() -> (B, B) {
    let Some(stat) = super::shared::read_first_line(Path::new("/proc/self/stat")) else {
        return (b"0".to_vec(), b"0".to_vec());
    };
    let rest = after_last(&stat, b") ");
    let w = words(rest);
    if w.len() >= 13 {
        (w[11].to_vec(), w[12].to_vec())
    } else {
        (b"0".to_vec(), b"0".to_vec())
    }
}

fn act_label(p: &[u8]) -> Option<&'static [u8]> {
    const L: [&[u8]; 3] = [b"AA", b"BT", b"BTSettings"];
    list_pos(b"com.google.android.projection.sink com.android.bluetooth com.android.btsettings", b' ', p).and_then(|i| L.get(i).copied())
}

/// `activity_service_field`: (PROC, ACT_SVC).
fn act_service(c: &[u8]) -> Option<(B, B)> {
    if !has(c, b"/") {
        return None;
    }
    let (pkg, cls) = (before(c, b"/"), after(c, b"/"));
    if pkg.is_empty() || cls.is_empty() {
        return None;
    }
    let proc_ = known_process(pkg);
    if proc_ == b"<other-process>" {
        return None;
    }
    let full = if sw(cls, b".") { cat(&[pkg, cls]) } else { cls.to_vec() };
    let svc = if safe_symbol(&full) { cls.to_vec() } else { b"<service-redacted>".to_vec() };
    Some((proc_, svc))
}

// A current state snapshot, not the number of delayed frames. Accept only
// the closed v2 schema, with the live timestamp prefix or filtered form.
pub(crate) fn aa_sync_signal(msg: &[u8]) -> Option<&'static str> {
    let row = match msg.strip_prefix(b"src=aa aaav ") {
        Some(row) => row,
        None if has_src(msg, b"aa", b"aaav") => after_word(msg, b"aaav"),
        None => return None,
    };
    if !fixed_fields(AA_AV2, row) {
        return None;
    }
    match (tokens(row).nth(4)?, tokens(row).nth(9)?) {
        (b"sync=0", b"on=0") => Some("aa_sync_idle"),
        (b"sync=1", b"on=0") => Some("aa_sync_requested"),
        (b"sync=1", b"on=1") => Some("aa_sync_on"),
        _ => None,
    }
}

/// `*' src=S K '*`(할당 없이).
fn has_src(m: &[u8], s: &[u8], k: &[u8]) -> bool {
    let mut i = 0;
    while let Some(p) = super::shared::find(m.get(i..).unwrap_or_default(), b" src=") {
        let r = m.get(i + p + 5..).unwrap_or_default();
        if sw(r, s) && r.get(s.len()) == Some(&b' ') && sw(r.get(s.len() + 1..).unwrap_or_default(), k) && r.get(s.len() + 1 + k.len()) == Some(&b' ') {
            return true;
        }
        i += p + 1;
    }
    false
}

/// `${m#* K }`(할당 없이).
fn after_word<'a>(m: &'a [u8], k: &[u8]) -> &'a [u8] {
    let mut i = 0;
    while let Some(p) = super::shared::find(m.get(i..).unwrap_or_default(), b" ") {
        let r = m.get(i + p + 1..).unwrap_or_default();
        if sw(r, k) && r.get(k.len()) == Some(&b' ') {
            return r.get(k.len() + 1..).unwrap_or_default();
        }
        i += p + 1;
    }
    m
}

/// 접두 a 뒤에서 b가 나오는 `'a'*'b'*` 모양.
fn pm(s: &[u8], a: &[u8], b: &[u8]) -> bool {
    sw(s, a) && has(s.get(a.len()..).unwrap_or_default(), b)
}

/// 접두 a, 접미 b(겹치지 않음).
fn ps(s: &[u8], a: &[u8], b: &[u8]) -> bool {
    s.len() >= a.len() + b.len() && sw(s, a) && ew(s, b)
}

impl BasicFilter {
    fn activity_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        let out: B;
        if sw(m, b"Start proc ") {
            let w = words(m);
            let Some(lab) = w.get(2).and_then(|p| act_label(p)) else { return false };
            let pkg = w[2];
            if !has(m, b"pid=") {
                return false;
            }
            let pid = chop_end(before(after(m, b"pid="), b" "), b",");
            if !number(pid) {
                return false;
            }
            out = cat(&[lab, b" process started pid=", pid, b" package=", pkg]);
        } else if pm(m, b"Process ", b" (pid ") {
            let pkg = before(chop(m, b"Process "), b" (pid ");
            let Some(lab) = act_label(pkg) else { return false };
            let pid = before(after(m, b"(pid "), b")");
            if !number(pid) || !has(m, b"has died") {
                return false;
            }
            out = cat(&[lab, b" process died pid=", pid, b" package=", pkg]);
        } else if pm(m, b"Process ", b" has crashed too many times: killing!") {
            let pkg = before(chop(m, b"Process "), b" has crashed too many times:");
            let p = known_process(pkg);
            if p == b"<other-process>" {
                return false;
            }
            out = cat(&[b"AM process crash-stop reason=excessive-crashes package=", &p]);
        } else if let Some(t) = m.strip_prefix(b"ANR in ") {
            let pkg = before(t, b" ");
            let Some(lab) = act_label(pkg) else { return false };
            out = cat(&[lab, b" ANR package=", pkg]);
        } else if let Some(t) = m.strip_prefix(b"Force stopping ") {
            let pkg = before(t, b" ");
            let Some(lab) = act_label(pkg) else { return false };
            out = cat(&[lab, b" force-stop package=", pkg]);
        } else if pm(m, b"Force finishing activity ", b"/") {
            let pkg = before(chop(m, b"Force finishing activity "), b"/");
            let Some(lab) = act_label(pkg) else { return false };
            out = cat(&[lab, b" activity finished package=", pkg]);
        } else if sw(m, b"Killing ") {
            let w = words(m);
            let r = w.get(1).copied().unwrap_or_default();
            if !has2(r, b":", b"/") {
                return false;
            }
            let pid = before(r, b":");
            if !number(pid) {
                return false;
            }
            let pkg = before(after(r, b":"), b"/");
            let Some(lab) = act_label(pkg) else { return false };
            out = cat(&[lab, b" process killed pid=", pid, b" package=", pkg]);
        } else if gm(m, b"Scheduling restart of crashed service * in *ms") || gm(m, b"Scheduling restart of crashed service * in *ms *") {
            let r = chop(m, b"Scheduling restart of crashed service ");
            let comp = before(r, b" in ");
            let delay = before(after(r, b" in "), b"ms");
            if !number(delay) {
                return false;
            }
            let Some((p, svc)) = act_service(comp) else { return false };
            out = cat(&[b"AM service restart reason=crashed package=", &p, b" service=", &svc, b" delay_ms=", delay]);
        } else if gm(m, b"Service crashed * times, stopping: ServiceRecord{*}*") {
            let cnt = before(chop(m, b"Service crashed "), b" times, stopping:");
            if !number(cnt) {
                return false;
            }
            let rec = before(after(m, b"ServiceRecord{"), b"}");
            let comp = tokens(rec).find(|w| has(w, b"/")).unwrap_or_default();
            let Some((p, svc)) = act_service(comp) else { return false };
            out = cat(&[b"AM service stopped reason=excessive-crashes count=", cnt, b" package=", &p, b" service=", &svc]);
        } else {
            return false;
        }
        self.out = out;
        true
    }

    fn activity_start_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if gm(m, b"START u0 {cmp=com.daudio.app.phoneprojection/.wireless.popup.WirelessAlertDialogActivity[ }]*")
            || gm(m, b"START u0 {* cmp=com.daudio.app.phoneprojection/.wireless.popup.WirelessAlertDialogActivity[ }]*")
        {
            return self.se(6, 38, 1, 0, 0);
        }
        if gm(m, b"START u0 {cmp=com.daudio.app.dipo/.ui.DipoActivity[ }]*") || gm(m, b"START u0 {* cmp=com.daudio.app.dipo/.ui.DipoActivity[ }]*") {
            return self.se(6, 38, 2, 0, 0);
        }
        false
    }

    fn switch_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if let Some(b) = m.strip_prefix(b"switchdiag ") {
            if !switch_diag_ok(b) {
                return false;
            }
            fill_parts(&mut self.out, &[b"switchdiag ", b]);
            return true;
        }
        const T: [(&[u8], &[u8]); 17] = [
            (b"ppstate", PPSTATE),
            (b"connmask", CONNMASK),
            (b"connstatus", CONNSTATUS),
            (b"connselect", CONNSELECT),
            (b"conncancel", CONNCANCEL),
            (b"conntable", CONNTABLE),
            (b"switchother", SWITCHOTHER),
            (b"sppin", SPPIN),
            (b"sppstate", SPPSTATE),
            (b"sppcheck", SPPCHECK),
            (b"ppdev", PPDEV),
            (b"connfront", CONNFRONT),
            (b"connhold", CONNHOLD),
            (b"connend", CONNEND),
            (b"connattach", CONNATTACH),
            (b"aaver", AAVER),
            (b"connbt", CONNBT),
        ];
        for (k, t) in T {
            if sw(m, k) && m.get(k.len()) == Some(&b' ') {
                return self.fixed_line(k, t, m.get(k.len() + 1..).unwrap_or_default(), b"");
            }
        }
        false
    }

    fn pattern_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        let t = chop_end(m, b" ");
        if let Some(b) = t.strip_prefix(b"scendiag ") {
            return self.fixed_line(b"scendiag", SCENDIAG, b, b"");
        }
        if let Some(b) = t.strip_prefix(b"patdiag ") {
            if !self.fixed_line(b"patdiag", PATDIAG, b, b"") {
                return false;
            }
            if t.len() != m.len() {
                self.patdiag_trailing += 1;
            }
            return true;
        }
        false
    }

    fn projected_line(&mut self, src: &[u8], marker: &[u8], table: &[u8], body: &[u8]) -> bool {
        let front: &[u8] = match src {
            b"aa" => b"src=aa ",
            b"cp" => b"src=cp ",
            b"stocknavi" => b"src=stocknavi ",
            _ => return false,
        };
        self.fixed_line(marker, table, body, front)
    }

    fn hud_line(&mut self, l: &Ln, src: &[u8], marker: &[u8]) -> bool {
        let body = after_word(l.msg, marker);
        let path = before(after(body, b"path="), b" ");
        let phone = matches!((src, path), (b"aa", b"1") | (b"cp", b"2"));
        let stock = src == b"stocknavi";
        let display = stock && matches!(path, b"3" | b"8");
        let table = match marker {
            b"hudtrap" if phone || stock && matches!(path, b"3" | b"4" | b"5" | b"6") => HUDTRAP,
            b"hudturn" if phone || display => HUDTURN,
            b"hudpe" if display && matches!(before(after(body, b" id="), b" "), b"3" | b"12") => HUDPE,
            b"hudsub2c" if phone || stock && path == b"4" => HUDSUB2C,
            b"hudremain" if stock && path == b"4" => HUDREMAIN,
            b"hudint" if stock && path == b"4"
                && matches!(before(after(body, b" type="), b" "), b"6116" | b"6117" | b"6121" | b"6124") => HUDINT,
            _ => return false,
        };
        if !self.projected_line(src, marker, table, body) {
            return false;
        }
        let minute = cat(&[l.date, b" ", before_last(l.clock, b":")]);
        if self.hud_min != minute {
            self.hud_min = minute;
            self.hud_in_min = 0;
        }
        if self.hud_in_min >= HUD_PER_MIN {
            self.hud_dropped += 1;
            self.hud_drop = true;
            self.out.clear();
            return false;
        }
        self.hud_in_min += 1;
        true
    }

    fn parse_pp_broadcast(out: &[u8]) -> Option<i32> {
        const K: &[u8] = b"Broadcast completed: result=";
        if !has(out, K) {
            return None;
        }
        let code = after_last(out, K);
        let n = code.iter().take_while(|c| c.is_ascii_digit()).count();
        match code.get(..n).unwrap_or_default() {
            [b'1', b'0', d @ b'1'..=b'9'] => Some(i32::from(d - b'0')),
            _ => None,
        }
    }

    /// `pp_ask`: `am broadcast`로 기기 번호를 묻는다(120 ms 빠른 폴링 + 지연 시 비차단 백그라운드 회수).
    fn pp_ask(&mut self, mac_raw: &[u8]) -> Option<i32> {
        use std::io::Read;
        use std::process::{Command, Stdio};
        use std::sync::atomic::Ordering;
        self.btdev_asks += 1;
        if self.btdev_busy.load(Ordering::Acquire) {
            return None;
        }
        let mac = String::from_utf8_lossy(mac_raw).into_owned();
        let mut child = Command::new("am")
            .args([
                "broadcast",
                "-a",
                "kr.danpung.ppdev.NUMBER",
                "-f",
                "0x10000000",
                "--es",
                "a",
                &mac,
                "com.daudio.app.phoneprojection",
            ])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .ok()?;
        let started = std::time::Instant::now();
        let fast_deadline = started + std::time::Duration::from_millis(120);
        loop {
            match child.try_wait() {
                Ok(Some(_)) => {
                    let mut out = B::new();
                    if let Some(mut so) = child.stdout.take() {
                        let _ = so.read_to_end(&mut out);
                    }
                    return Self::parse_pp_broadcast(&out);
                }
                Ok(None) if std::time::Instant::now() < fast_deadline => {
                    std::thread::sleep(std::time::Duration::from_millis(5));
                }
                Ok(None) => {
                    self.btdev_busy.store(true, Ordering::Release);
                    let mac_key = mac_raw.to_vec();
                    let sink = self.btdev_async.clone();
                    let busy = self.btdev_busy.clone();
                    let slow_deadline = started + std::time::Duration::from_secs(3);
                    let (tx, rx) = std::sync::mpsc::sync_channel::<std::process::Child>(1);
                    if std::thread::Builder::new()
                        .name("DLogdPpAsk".into())
                        .spawn(move || {
                            let Ok(mut child) = rx.recv() else {
                                busy.store(false, Ordering::Release);
                                return;
                            };
                            loop {
                                match child.try_wait() {
                                    Ok(Some(_)) => break,
                                    Ok(None) if std::time::Instant::now() < slow_deadline => {
                                        std::thread::sleep(std::time::Duration::from_millis(25));
                                    }
                                    _ => {
                                        let _ = child.kill();
                                        let _ = child.wait();
                                        busy.store(false, Ordering::Release);
                                        return;
                                    }
                                }
                            }
                            let mut out = B::new();
                            if let Some(mut so) = child.stdout.take() {
                                let _ = so.read_to_end(&mut out);
                            }
                            if let Some(no) = Self::parse_pp_broadcast(&out) {
                                if let Ok(mut q) = sink.lock() {
                                    if q.len() < BTDEV_KEEP {
                                        q.push((mac_key, no));
                                    }
                                }
                            }
                            busy.store(false, Ordering::Release);
                        })
                        .is_ok()
                    {
                        let _ = tx.send(child);
                    } else {
                        let _ = child.kill();
                        let _ = child.wait();
                        self.btdev_busy.store(false, Ordering::Release);
                    }
                    return None;
                }
                Err(_) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    return None;
                }
            }
        }
    }

    fn bt_uptime() -> i32 {
        let raw = uptime_raw().unwrap_or_default();
        let s = before(&raw, b".");
        if digits(s) {
            num(s)
        } else {
            0
        }
    }

    fn pp_proc_note(&mut self, l: &Ln) {
        let m = l.msg;
        if sw(m, b"Start proc com.daudio.app.phoneprojection ") || sw(m, b"Process com.daudio.app.phoneprojection (pid ") {
            self.btdev.clear();
            if let Ok(mut q) = self.btdev_async.lock() {
                q.clear();
            }
            self.btdev_fails = 0;
            self.btdev_fail_at = 0;
        }
    }

    fn bt_dev(&mut self, l: &Ln, domain: i32, event: i32) {
        // A historical address must never initiate a live PP request.
        if self.memory.is_some() { return; }
        if let Ok(mut q) = self.btdev_async.lock() {
            for (k, no) in q.drain(..) {
                if self.btdev.len() < BTDEV_KEEP && !self.btdev.iter().any(|(ek, _)| *ek == k) {
                    self.btdev.push((k, no));
                }
            }
        }
        let (mut dev, mut src) = (0i32, 0i32);
        if let Some(i) = mac_pos(l.msg) {
            let raw = l.msg.get(i..i + 17).unwrap_or_default();
            let mac: B = upper(raw).into_iter().map(|c| if c == b'-' { b':' } else { c }).collect();
            if let Some((_, no)) = self.btdev.iter().find(|(k, _)| *k == mac) {
                dev = *no;
                src = 1;
            }
            if src == 0 {
                if self.btdev_fails >= BTDEV_FAIL_MAX {
                    let up = Self::bt_uptime();
                    if up - self.btdev_fail_at >= BTDEV_REARM || up < self.btdev_fail_at {
                        self.btdev_fails = 0;
                    }
                }
                if self.btdev.len() >= BTDEV_KEEP {
                    src = 3;
                } else if self.btdev_fails >= BTDEV_FAIL_MAX {
                    src = 2;
                } else if let Some(no) = self.pp_ask(&mac) {
                    self.btdev.push((mac, no));
                    dev = no;
                    src = 1;
                } else {
                    self.btdev_fails += 1;
                    self.btdev_unanswered += 1;
                    self.btdev_fail_at = Self::bt_uptime();
                    src = 2;
                }
            }
        }
        let mut e = b"btdev v=2 domain=".to_vec();
        for (k, v) in [(&b""[..], domain), (b" event=", event), (b" dev=", dev), (b" src=", src)] {
            e.extend_from_slice(k);
            put(&mut e, v);
        }
        self.extra = e;
    }

    fn trap_bar_line(&mut self, l: &Ln, src: &[u8]) -> bool {
        let body = after(l.msg, b" trapbar ");
        let event = before(after(body, b" ev="), b" ");
        let path = before(after(body, b" path="), b" ");
        let table = match (src, path, event) {
            (b"stocknavi", b"1" | b"2", b"18") => TRAPHELD,
            (b"stocknavi", b"1" | b"2", b"19") => TRAPZONE,
            (b"stocknavi", b"0" | b"1" | b"2", [b'1'..=b'9'] | b"13") => TRAPBAR,
            (b"aa", b"1", [b'1', b'0'..=b'2' | b'4'..=b'7'])
            | (b"cp", b"2", [b'1', b'0'..=b'2' | b'4'..=b'7']) => TRAPBAR,
            _ => return false,
        };
        self.projected_line(src, b"trapbar", table, body)
    }

    fn hud_junction_line(&mut self, l: &Ln, src: &[u8]) -> bool {
        let body = after(l.msg, b" hudjv ");
        let ev = before(after(body, b" ev="), b" ");
        matches!((src, ev), (b"cp", [b'1'..=b'6']) | (b"stocknavi", [b'7' | b'8']))
            && self.projected_line(src, b"hudjv", HUDJV, body)
    }

    fn tbt_line(&mut self, l: &Ln, src: &[u8]) -> bool {
        let body = after(l.msg, b" tbtout ");
        let path = before(after(body, b"path="), b" ");
        matches!((src, path), (b"aa", b"1") | (b"cp", b"2") | (b"stocknavi", b"3" | b"4" | b"5"))
            && self.projected_line(src, b"tbtout", TBTOUT, body)
    }

    fn owner_event(&mut self, e: i32) -> bool {
        self.out.clear();
        self.out.extend_from_slice(b"ppowner v=1 event=");
        put(&mut self.out, e);
        true
    }

    fn owner_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        const T: [&[u8]; 26] = [
            b"wireless connected submitted from native session",
            b"wireless end submitted after inactive barrier",
            b"r4 previous wireless end submitted after generation change",
            b"native disconnect reported error; no end submitted",
            b"operation unavailable; no synthetic completion",
            b"worker rejected operation",
            b"worker rejected delayed operation",
            b"r4 connected held until previous session end is submitted",
            b"r4 explicit native connect reported error; explicit lock released, no state published",
            b"explicit wireless native connect requested",
            b"explicit paired-peer bootstrap requested",
            b"r4 explicit connect produced no native session; explicit lock released",
            b"r4 explicit target cancelled before any native session; explicit lock released",
            b"r4 cancelled explicit target started late; ending its native session",
            b"r4 native identity belongs to another learned phone; session not attributed",
            b"r4 native identity differs from learned peer; session not attributed",
            b"r4 owed end dropped after profile change",
            b"r4 owed end unavailable; dropped",
            b"attach unavailable",
            b"receiver removal unavailable",
            b"cp theme bootstrap failed; detached half-open comp4 iap2",
            b"cp theme guard tripped; detached half-open comp4 iap2",
            b"cp queued attach skipped while aa active",
            b"cp auto attach skipped while aa active",
            b"cp ignored stale comp4 disconnect during pending bt attach",
            b"cp fresh bond attach allowed during aa",
        ];
        if let Some(i) = T.iter().position(|t| *t == m) {
            return self.owner_event(if i < 20 { i as i32 + 1 } else { i as i32 + 69 });
        }
        // 95번부터. 저장된 기록의 뜻이 바뀌지 않도록 순서를 지키고 끝에만 추가한다.
        const MORE: &[u8] = b"cp blocked peer reconnected unsolicited; ending native session|\
              cp unsolicited wireless details skipped while aa active|\
              cp unsolicited wireless start aborted while aa active|\
              wired cp disconnect requested for switch|\
              details silent 13|\
              publish silent 24|\
              cp explicit finalize detaches active bt attach|\
              cp explicit disconnect detaches active bt attach|\
              r4 detach not confirmed by iAP2; bridge attach flag released|\
              r4 explicit paired-peer bootstrap after detach|\
              r4 explicit peer supersedes another phone's BT attach; detach sent|\
              r4 newer explicit connect supersedes one with no native session|\
              r4 previous session end carried across explicit connect|\
              r4 previous session end carried into new native epoch|\
              cp connect deferred while unposted session in flight|\
              cp early spp buffered while selection verifying|\
              cp early queued spp buffered while selection verifying|\
              cp fresh bond armed|\
              cp restored sSession on iap2 comp4 connected|\
              cp return SPP unavailable|\
              cp skip wireless resetUSB|\
              r4 bridge address follows explicit learned peer|\
              r4 bridge address kept: another phone's BT attach is live|\
              r4 bridge gate off; explicit peer waits for the other phone's BT attach|\
              r4 CarPlay-channel handover uses owner peer, not stale bridge address|\
              r4 CP record deleted between sessions; registering again like stock|\
              r4 owed end already cleared on remote|\
              r4 owed end exhausted retries; unconfirmed|\
              wireless connected confirmed from remote state|\
              wireless end confirmed cleared on remote|\
              wireless end unavailable; retry scheduled|\
              automatic peer unavailable|\
              queued peer unavailable|\
              connect request unavailable|\
              climate marker not cleared|\
              climate unavailable|\
              theme marker not cleared|\
              theme unavailable|\
              screen width unavailable|\
              panel lifecycle unavailable|\
              panel lifecycle removal unavailable|\
              cp auto arm skipped teardown|\
              cp recovery hold unknown|\
              cp auto screen_en gen=|\
              cp auto enter unsafe_video gen=|\
              cp auto enter screen_err gen=|\
              cp auto play deferred_screen gen=|\
              wireless end unavailable";
        // 세대 번호가 붙는 문장은 '='까지만 비교하고 번호만 남긴다.
        let value = after_last(m, b"=");
        let named = if digits(value) { chop_end(m, value) } else { m };
        if let Some(i) = list_pos(MORE, b'|', named) {
            return self.owner_event(95 + i as i32);
        }
        if gm(m, b"cp video command=[0-4] submitted=[01]") {
            fill_parts(&mut self.out, &[b"cpvideo v=1 cmd=", before(chop(m, b"cp video command="), b" "), b" ok=", after_last(m, b"=")]);
            return true;
        }
        false
    }

    fn owner_auto_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        // (형태 0 같음·1 접두·2 glob, 무늬, op, why).
        const T: [(u8, &[u8], u8, u8); 13] = [
            (1, b"cp auto arm gen=", 0, 1),
            (0, b"cp recovery hold screen", 1, 1),
            (1, b"cp auto enter fallback Z(0) gen=", 1, 2),
            (1, b"cp auto enter already_fg gen=", 1, 3),
            (1, b"cp auto enter blocked gen=", 1, 4),
            (1, b"cp auto enter teardown gen=", 1, 4),
            (0, b"cp recovery hold paused", 2, 1),
            (1, b"cp recovery hold vehicle audio mode=", 2, 2),
            (2, b"cp auto play sent gen=* main=[01]", 2, 3),
            (1, b"cp auto play focus_denied gen=", 2, 4),
            (1, b"cp auto play noop_playing gen=", 2, 5),
            (1, b"cp auto play teardown gen=", 2, 6),
            (1, b"cp auto play blocked gen=", 2, 6),
        ];
        let hit = T.iter().find(|(k, p, _, _)| match k {
            0 => m == *p,
            1 => sw(m, p),
            _ => gm(m, p),
        });
        let (op, why): (i32, i32) = if let Some(&(_, _, op, why)) = hit {
            (i32::from(op), i32::from(why))
        } else if sw(m, b"cp auto first_frame_retry ") {
            if !cp_link_int_ok(after_last(m, b" gen="), false) {
                return false;
            }
            let why = match before_last(m, b" gen=") {
                part if part == b"cp auto first_frame_retry blocked" => 1,
                part if part == b"cp auto first_frame_retry lost_screen" => 2,
                part if part == b"cp auto first_frame_retry fg_changed" => 3,
                _ => return false,
            };
            (3, why)
        } else {
            return false;
        };
        let mut o = b"cpauto v=1 op=".to_vec();
        put(&mut o, op);
        o.extend_from_slice(b" why=");
        put(&mut o, why);
        self.out = o;
        true
    }

    fn owner_keepbt_line(&mut self, l: &Ln) -> bool {
        const E: [i32; 5] = [21, 22, 86, 87, 88];
        let k = b"cp keepbt passed disable|cp keepbt skipped disable|cp keepbt skipped disable after wireless end|cp keepbt passed disable usb|cp keepbt passed disable switch off";
        match list_pos(k, b'|', l.msg).and_then(|i| E.get(i)) {
            Some(&e) => self.owner_event(e),
            None => false,
        }
    }

    fn owner_fallback_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        let tail = num(after_last(m, b" "));
        const E: [i32; 13] = [23, 24, 25, 26, 27, 28, 29, 30, 43, 44, 45, 46, 49];
        let k = b"cp fallback started|cp fallback bootstrap requested|cp fallback no session|cp fallback session created|cp fallback refused|cp fallback cancelled|bootstrap silent no owner|run silent register|details unavailable|cp explicit session ended unpublished; explicit lock released|cp fallback waits for live attach|cp fallback detaches ended attach|cp key popup kept";
        let e = match list_pos(k, b'|', m).and_then(|i| E.get(i)) {
            Some(&e) => e,
            _ if gm(m, b"details silent [1-9]") || gm(m, b"details silent 1[0-2]") => 30 + tail,
            _ if gm(m, b"publish silent [1-9]") || gm(m, b"publish silent 1[0-9]") || gm(m, b"publish silent 2[0-3]") => 50 + tail,
            _ if gm(m, b"connect silent [1-6]") => 79 + tail,
            _ => return false,
        };
        self.owner_event(e)
    }

    /// `owner_cpstop_line` · `owner_call_line` · `owner_aaclim_line`.
    fn owner_family(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if sw(m, b"cpstop v=2 ") {
            return self.fixed_line(b"cpstop", CPSTOP2, chop(m, b"cpstop "), b"");
        }
        const T: [(&[u8], &[u8]); 6] = [
            (b"cpstop", CPSTOP),
            (b"callsub", CALLSUB),
            (b"callkey", CALLKEY),
            (b"callstock", CALLSTOCK),
            (b"nowsub", NOWSUB),
            (b"aaclim", AACLIM),
        ];
        for (k, t) in T {
            if sw(m, k) && m.get(k.len()) == Some(&b' ') {
                return self.fixed_line(k, t, m.get(k.len() + 1..).unwrap_or_default(), b"");
            }
        }
        false
    }

    fn owner_cplayout_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if sw(m, b"routesub v=1 ") {
            return self.fixed_line(b"routesub", ROUTESUB, chop(m, b"routesub "), b"");
        }
        const T: [(&[u8], &[u8], &[u8]); 8] = [
            (b"cptheme v=2 ", b"cptheme", CPTHEME2),
            (b"cptheme ", b"cptheme", CPTHEME),
            (b"cpsess v=2 ", b"cpsess", CPSESS2),
            (b"cpsess ", b"cpsess", CPSESS),
            (b"cpsessx ", b"cpsessx", CPSESSX),
            (b"cplayout v=2 ", b"cplayout", CPLAYOUT2),
            (b"cplayout ", b"cplayout", CPLAYOUT),
            (b"cpframe ", b"cpframe", CPFRAME),
        ];
        for (p, k, t) in T.iter().take(7) {
            if sw(m, p) {
                return self.fixed_line(k, t, m.get(k.len() + 1..).unwrap_or_default(), b"");
            }
        }
        if sw(m, b"cpreq ") {
            if !self.fixed_line(b"cpreq", CPREQ, chop(m, b"cpreq "), b"") {
                return false;
            }
            self.cp_boot_request(l);
            return true;
        }
        if let Some((_, k, t)) = T.get(7) {
            if sw(m, b"cpframe ") {
                return self.fixed_line(k, t, chop(m, b"cpframe "), b"");
            }
        }
        false
    }
}

impl BasicFilter {
    // Append only accepted bytes. Unknown keys write nothing. The return
    // value distinguishes an exact token from one requiring secondary scans.
    fn own_pair(&mut self, w: &[u8]) -> Option<bool> {
        let key = before(w, b"=");
        let v = after(w, b"=");
        let lowhex = |c: &u8| c.is_ascii_digit() || (b'a'..=b'f').contains(c);
        let (valid, exact) = match key {
            b"t" => (v.len() == 13 && v.first() == Some(&b'1') && digits(v), true),
            b"up" | b"ts" => (
                digits(v) && v.len() < 12 && (v.len() < 2 || v.first() != Some(&b'0')),
                true,
            ),
            _ if in_list(INT_KEYS, key) => (log_int(v), false),
            b"ep" => {
                let head = before(v, b"/");
                (
                    log_int(head) && (head.len() == v.len() || log_int(after(v, b"/"))),
                    false,
                )
            }
            b"lane_m" => {
                // The OEM can run these fields together. Validate and mask
                // each integer independently, before exposing either value.
                let first = before(v, b"epoch=");
                self.number_field(b"lane_m=", first);
                if first.len() < v.len() {
                    self.number_field(b" epoch=", after(v, b"epoch="));
                }
                return Some(false);
            }
            b"pub" | b"P" => (v == b"-" || guide_tuple(v), true),
            b"hex" | b"after" => (matches!(v.len(), 162 | 86) && v.iter().all(lowhex), false),
            b"ar" | b"out.ar" => (arrow_list(v), true),
            b"from" | b"to" | b"sig" => (
                (v.len() == 8 && v.iter().all(lowhex)) || (key == b"sig" && v == b"-"),
                true,
            ),
            b"road" => (v == b"null" || gm(v, b"[1-9]") || gm(v, b"1[0-6]"), true),
            b"b0" | b"out.b2" => (hex2(v), true),
            b"st" | b"out.st" => (byte_list(v), false),
            b"other" => (frame_other(v), false),
            b"remain" => (remain_value(v), false),
            part if crate::is_one_of(
                part,
                &[
                    b"src", b"act", b"attr", b"b", b"gate", b"ipc", b"why", b"M", b"role", b"tick",
                ],
            ) =>
            {
                (in_list(SRC_VALUES, v) || gm(v, b"[A-Z?]->[A-Z?]"), false)
            }
            b"key" => (
                crate::is_one_of(v, &[b"sys.danpung.aa", b"sys.danpung.cp"]),
                false,
            ),
            b"build" => (
                gm(
                    v,
                    b"danpung-+([0-9]).+([0-9]).+([0-9])?(-r+([0-9])?([a-z]))",
                ),
                true,
            ),
            b"caller" => {
                self.out.extend_from_slice(b"caller=<symbol-redacted>");
                return Some(false);
            }
            _ => return None,
        };
        if valid {
            self.out.extend_from_slice(w);
        } else {
            self.out.extend_from_slice(key);
            self.out.extend_from_slice(b"=<value-redacted>");
            self.masked = true;
        }
        Some(valid && exact)
    }

    fn number_field(&mut self, label: &[u8], value: &[u8]) {
        self.out.extend_from_slice(label);
        if log_int(value) {
            self.out.extend_from_slice(value);
        } else {
            self.out.extend_from_slice(b"<value-redacted>");
            self.masked = true;
        }
    }

    // Work on this token only. A number in another approved token cannot
    // combine with it to look like a phone number or a vehicle identifier.
    fn mask_word(&mut self, at: usize) {
        let Some(word) = self.out.get(at..) else {
            return;
        };
        if mac_pos(word).is_some() {
            let replacement = mac_mask(word);
            self.out.truncate(at);
            self.out.extend_from_slice(&replacement);
            self.masked = true;
        }
        let Some(word) = self.out.get(at..) else {
            return;
        };
        if sw(word, b"hex=") || sw(word, b"after=") {
            return;
        }
        if has_vin(word) {
            self.out.truncate(at + before(word, b"=").len());
            self.out.extend_from_slice(b"=<VIN>");
            self.masked = true;
        }
        let Some(word) = self.out.get_mut(at..) else {
            return;
        };
        if has_d9(word)
            || gm(word, b"*[0-9]-[0-9][0-9][0-9][0-9]-[0-9][0-9][0-9][0-9]*")
            || gm(word, b"*[0-9]-[0-9][0-9][0-9]-[0-9][0-9][0-9][0-9]*")
            || gm(word, b"*[0-9].[0-9]*.[0-9]*")
        {
            for c in word {
                if c.is_ascii_digit() {
                    *c = b'#';
                }
            }
            self.masked = true;
        }
    }

    fn own_tokens(&mut self, m: &[u8]) -> bool {
        self.out.clear();
        for word in tokens(m) {
            let old = self.out.len();
            if old != 0 {
                self.out.push(b' ');
            }
            let at = self.out.len();
            if has(word, b"=") {
                match self.own_pair(word) {
                    Some(true) => continue,
                    Some(false) => {}
                    None => {
                        self.out.truncate(old);
                        continue;
                    }
                }
            } else if word
                .strip_prefix(b"lanes-v")
                .map_or_else(|| in_list(OWN_WORDS, word), |v| v.len() < 5 && digits(v))
            {
                self.out.extend_from_slice(word);
            } else {
                self.out.truncate(old);
                continue;
            }
            self.mask_word(at);
        }
        !self.out.is_empty()
    }

    fn own_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if l.tag == b"DanpungLane" && l.level == b"I" {
            if let Some(body) = m.strip_prefix(b"labkey v=2 ") {
                if crate::is_one_of(body, &[b"aa,keys,0", b"aa,keys,11", b"cp,knob,0", b"cp,knob,1"])
                    || std::str::from_utf8(body).is_ok_and(crate::ctl::lab::key_report)
                {
                    self.out.extend_from_slice(m);
                    return true;
                }
                return false;
            }
        }
        if m == b"RouteGuidanceComponent adds 7 MaxLaneGuidanceDescriptionLength=64, 8 MaxLaneGuidanceStorageCapacity=1" {
            self.out = b"cp_capability built=1 enabled=1 ids=3 limit=64 slots=1".to_vec();
            return true;
        }
        if m == b"RouteGuidanceComponent without lane guidance (persist.danpung.cp.lanes=0, compatibility identification)" {
            self.out = b"cp_capability built=1 enabled=0 ids=0 limit=0 slots=0".to_vec();
            return true;
        }
        let src = |s: &[u8], k: &[u8]| has_src(m, s, k);
        let body = |k: &[u8]| after_word(m, k);
        if src(b"aa", b"navdiag") {
            let b = body(b"navdiag");
            if !nav_diag_ok(b) {
                return false;
            }
            fill_parts(&mut self.out, &[b"src=aa navdiag ", b]);
            return true;
        }
        if src(b"aa", b"navlane") {
            return self.fixed_line(b"navlane", NAVLANE, body(b"navlane"), b"src=aa ");
        }
        if src(b"aa", b"navlegacy") {
            let b = body(b"navlegacy");
            if !nav_legacy_ok(b) {
                return false;
            }
            fill_parts(&mut self.out, &[b"src=aa navlegacy ", b]);
            return true;
        }
        if src(b"aa", b"navmain") {
            let b = body(b"navmain");
            if !nav_main_ok(b) {
                return false;
            }
            fill_parts(&mut self.out, &[b"src=aa navmain ", b]);
            return true;
        }
        if let Some(b) = m.strip_prefix(b"cpdiag ") {
            if !cp_diag_ok(b) {
                return false;
            }
            fill_parts(&mut self.out, &[b"cpdiag ", b]);
            return true;
        }
        if sw(m, b"themegate v=2 ") {
            return l.tag == b"DanpungCpLanes" && self.fixed_line(b"themegate", THEMEGATE2, chop(m, b"themegate "), b"");
        }
        if sw(m, b"themegate ") {
            return l.tag == b"DanpungCpLanes" && self.fixed_line(b"themegate", THEMEGATE, chop(m, b"themegate "), b"");
        }
        for s in [&b"aa"[..], b"cp", b"stocknavi"] {
            if src(s, b"tbtout") {
                return self.tbt_line(l, s);
            }
        }
        const S1: [(&[u8], &[u8], &[u8]); 5] = [
            (b"aa", b"arwin", ARWIN),
            (b"cp", b"arwin", ARWIN),
            (b"cp", b"cplabel", CPLABEL),
            (b"aa", b"refresh", REFRESH),
            (b"cp", b"refresh", REFRESH),
        ];
        for (s, k, t) in S1 {
            if src(s, k) {
                return self.projected_line(s, k, t, body(k));
            }
        }
        if has(m, b" src=aa hud") || has(m, b" src=cp hud") || has(m, b" src=stocknavi hud") {
            let s0 = after(m, b" src=");
            let mk = before(after(s0, b" "), b" ");
            let s = before(s0, b" ");
            if crate::is_one_of(mk, &[
                b"hudtrap",
                b"hudturn",
                b"hudpe",
                b"hudsub2c",
                b"hudremain",
                b"hudint",
            ]) {
                return self.hud_line(l, s, mk);
            }
            if mk == b"hudjv" && matches!(s, b"cp" | b"stocknavi") {
                return self.hud_junction_line(l, s);
            }
            return false;
        }
        for s in [&b"stocknavi"[..], b"aa", b"cp"] {
            if src(s, b"trapbar") {
                return self.trap_bar_line(l, s);
            }
        }
        if src(b"stocknavi", b"barresult") {
            return self.fixed_line(b"barresult", BAR_RESULT, body(b"barresult"), b"src=stocknavi ");
        }
        if src(b"aa", b"aaav") {
            let row=body(b"aaav");
            let schema = if row.starts_with(b"v=2 ") { AA_AV2 } else { AA_AV };
            return self.fixed_line(b"aaav", schema, row, b"src=aa ");
        }
        if src(b"aa", b"aagal") {
            let row=body(b"aagal");
            let schema = if row.starts_with(b"v=2 ") { AA_GAL2 } else { AA_GAL };
            return self.fixed_line(b"aagal", schema, row, b"src=aa ");
        }
        const S2: [(&[u8], &[u8]); 9] = [(b"aabuf", AA_BUF), (b"aapark", AA_PARK), (b"aasink", AASINK), (b"navfilter", NAVFILTER), (b"navproto", NAVPROTO), (b"aaside", AASIDE), (b"aactl", AACTL), (b"aaaudio", AAAUDIO), (b"navhold", NAVHOLD)];
        for (k, t) in S2 {
            if src(b"aa", k) {
                return self.fixed_line(k, t, body(k), b"src=aa ");
            }
        }
        if has(m, b"aaplay") {
            return src(b"aa", b"aaplay") && self.fixed_line(b"aaplay", AAPLAY, body(b"aaplay"), b"src=aa ");
        }
        const LIB: [(&[u8], &[u8]); 4] = [(b"aaversion", AAVERSION), (b"aaraw", AARAW), (b"aakind", AAKIND), (b"aasdp", AASDP)];
        for (k, t) in LIB {
            if sw(m, k) && m.get(k.len()) == Some(&b' ') {
                return self.fixed_line(k, t, m.get(k.len() + 1..).unwrap_or_default(), b"src=aa ");
            }
        }
        const S3: [(&[u8], &[u8]); 3] = [(b"navinit", NAVINIT), (b"navstart", NAVSTART), (b"navsession", NAVSESSION)];
        for (k, t) in S3 {
            if src(b"aa", k) {
                return self.fixed_line(k, t, body(k), b"src=aa ");
            }
        }
        if tokens(OWN_REJECT).any(|k| has(m, k)) || has(m, b" refresh v=") || tokens(OWN_REJECT2).any(|k| has(m, k)) {
            return false;
        }
        if has(m, b"Exception") || has(m, b"Error") || has(m, b"disabled for this process:") {
            self.out = b"Danpung diagnostic failure <details-redacted>".to_vec();
            return true;
        }
        self.own_tokens(m)
    }

    // ---------------------------------------------------------------- 순정 시스템 줄

    /// 고정 행 표: (본문, 접두 여부, d, e, a). 셸 case 순서대로 처음 맞는 행을 낸다.
    fn rows(&mut self, t: &[Row], m: &[u8]) -> Option<bool> {
        let r = t.iter().find(|r| if r.1 { sw(m, r.0) } else { m == r.0 })?;
        Some(self.se(i32::from(r.2), i32::from(r.3), i32::from(r.4), 0, 0))
    }

    fn aa_system_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if let Some(b) = m.strip_prefix(b"AudioFocusManager : ") {
            const CH: [&[u8]; 3] = [b"==> onAudioFocusChange media, focus = ", b"==> onAudioFocusChange voice, focus = ", b"==> onAudioFocusChange guidance, focus = "];
            for (i, p) in CH.iter().enumerate() {
                if let Some(n) = b.strip_prefix(*p) {
                    return in_list(b"-3 -2 -1 0 1 2 3 4", n) && self.se(1, 1, i as i32 + 1, num(n), 0);
                }
            }
            const AF: [Row; 6] = [
                (b"==> onAudioFocusChange media, GPM_DISCONNECTED", false, 1, 2, 1),
                (b"==> onAudioFocusChange voice, GPM_DISCONNECTED", false, 1, 2, 2),
                (b"==> onAudioFocusChange guidance, GPM_DISCONNECTED", false, 1, 2, 3),
                (b"tryGetAudioFocus: try count reaches the MAX. make AUDIOFOCUS to LOSS_TRANSIENT", false, 1, 6, 0),
                (b"==> setPhoneFocusState (HU->MD), GPM_DISCONNECTED", false, 1, 7, 0),
                (b"abandonAudioFocus", false, 1, 8, 0),
            ];
            if let Some(r) = self.rows(&AF, b) {
                return r;
            }
            const N: [(&[u8], i32, i32); 3] = [
                (b"==> onAudioFocusRequest (MD->HU), request = ", 3, 8),
                (b"==> setPhoneFocusState (HU->MD), focusState = ", 4, 8),
                (b"requestAudioFocus result = ", 5, 1),
            ];
            for (p, e, hi) in N {
                if let Some(n) = b.strip_prefix(p) {
                    return diag_int(n, 0, hi) && self.se(1, e, num(n), 0, 0);
                }
            }
            return false;
        }
        if let Some(b) = m.strip_prefix(b"GalReceiverService : ") {
            const G: [Row; 10] = [
                (b"USB dbus reset success", false, 3, 1, 0),
                (b"USB dbus reset file not found. Exception: FileNotFoundException", true, 3, 2, 1),
                (b"USB dbus reset failed. Exception: IOException", true, 3, 2, 2),
                (b"USB dbus reset failed. Exception: SecurityException", true, 3, 2, 3),
                (b"resetVBUS USB vbus reset success", false, 3, 3, 0),
                (b"USB vbus reset failed. e = ", true, 3, 4, 0),
                (b"connectWiredSession ==> START USB SESSION", false, 3, 5, 0),
                (b"==> USB Session Disconnected, but SPP Connected! so Wireless connect available!", false, 3, 6, 1),
                (b"==> USB Session Disconnected, but USB Cable is not UNPLUG!", false, 3, 6, 2),
                (b"==> Wireless Session Disconnected, but Same Device is USB connected!", false, 3, 6, 3),
            ];
            return self.rows(&G, b).unwrap_or(false);
        }
        false
    }

    fn cp_boot_request(&mut self, l: &Ln) {
        let tx = num(before(after_last(&self.out, b" tx="), b" "));
        let prev = self.cp_boot_last_tx;
        if !has(&self.out, b" rec=1 ") {
            return;
        }
        if tx < self.cp_boot_last_tx {
            self.cp_boot_tx = 0;
            self.cp_boot_prev_fail = 0;
        }
        if tx <= self.cp_boot_last_tx {
            self.cp_boot_last_tx = tx;
            return;
        }
        self.cp_boot_last_tx = tx;
        if !(has(&self.out, b" ev=0 ") && gm(&self.out, b"* ev=0 * last=1")) {
            return;
        }
        if !(prev >= 0 && self.cp_boot_start >= 0 && tx > 0 && tx < 9999) {
            return;
        }
        let sec = clock_secs(l.clock);
        let mut age = sec - self.cp_boot_start;
        if l.date != self.cp_boot_date {
            if !(self.cp_boot_start >= 86370 && sec <= 30 && next_date(&self.cp_boot_date, l.date)) {
                return;
            }
            age += 86400;
        }
        if !(0..=30).contains(&age) {
            return;
        }
        self.cp_boot_tx = if self.cp_boot_tx == 0 { tx } else { -1 };
    }

    fn cp_boot_sockets(&mut self) {
        self.cp_boot_tcp = 0;
        self.cp_boot_tables = 0;
        if self.cp_boot_port <= 0 {
            return;
        }
        for (bit, p) in [(1i32, "/proc/net/tcp"), (2, "/proc/net/tcp6")] {
            let Ok(data) = std::fs::read(root(p)) else { continue };
            let mut lines: Vec<&[u8]> = data.split(|&c| c == b'\n').collect();
            lines.pop();
            for line in lines {
                let w = words(line);
                let slot = w.first().copied().unwrap_or_default();
                if slot == b"sl" {
                    self.cp_boot_tables |= bit;
                    continue;
                }
                let hex = after_last(w.get(1).copied().unwrap_or_default(), b":");
                if hex.len() != 4 || !hex.iter().all(u8::is_ascii_hexdigit) {
                    continue;
                }
                let port = hex.iter().fold(0i32, |a, &c| a * 16 + (c as char).to_digit(16).unwrap_or(0) as i32);
                if port != self.cp_boot_port {
                    continue;
                }
                let st = if w.len() >= 4 { w[3] } else { b"" };
                self.cp_boot_tcp |= match st {
                    b"0A" => 1,
                    b"03" => 2,
                    b"01" => 4,
                    part if crate::is_one_of(part, &[b"04", b"05", b"06", b"08", b"09", b"0B"]) => 8,
                    _ => 0,
                };
            }
        }
    }

    fn cp_boot_line(&mut self, l: &Ln) -> bool {
        let j = cat(&[l.tag, b":", l.msg]);
        let j = j.as_slice();
        // (형태 0 같음·1 접두·2 glob, 무늬, 단계, 1 표본·2 종단). 셸 case 순서.
        const T: [(u8, &[u8], u8, u8); 21] = [
            (0, b"CarPlay_:[ DipoService ] startCarPlaySession() : isCpPhoneBtAudioPlaying = false", 1, 0),
            (0, b"CarPlay_:[ DipoService ] startCarPlaySession() : isCpPhoneBtAudioPlaying = true", 1, 0),
            (1, b"TccCarPlay:[AirPlay] Registering Bonjour _airplay._tcp. port ", 2, 1),
            (0, b"TccCarPlay:[AirPlay] AirPlay servers started", 3, 0),
            (0, b"TccCarPlay:[CarPlayControl] CarPlayControlClientStart: 0/0x0", 4, 0),
            (0, b"TccCarPlay:[CarPlayControl] CarPlayControlClientStart: 0/0x0 ", 4, 0),
            (2, b"TccCarPlay:\\[CarPlayControl] CarPlayControlClientStart: -[1-9]*", 5, 0),
            (2, b"TccCarPlay:\\[CarPlayControl] CarPlayControlClientStart: [1-9]*", 5, 0),
            (2, b"hostapd:* AP-STA-CONNECTED *", 6, 0),
            (2, b"dnsmasq:*DHCPACK(*) *", 7, 1),
            (1, b"TccCarPlay:[AirPlay] Closing  connection from ", 8, 0),
            (1, b"TccCarPlay:[AirPlay] ### Setup session failed: ", 9, 0),
            (1, b"TccCarPlay:[AirPlay] ### Control setup failed: ", 9, 0),
            (1, b"CarPlay_:[ DipoService ] displayConnectionError() mConnectionErrorCnt:", 12, 3),
            (1, b"TccCarPlay:[CarPlayControl] Created controller [", 14, 0),
            (2, b"TccCarPlay:\\[CarPlayControl] Controller \\[*] Activated Service \\[*", 15, 0),
            (1, b"TccCarPlay:[AirPlay] ### Control pair-setup HK failed: ", 16, 0),
            (1, b"TccCarPlay:[AirPlay] ### Control pair-verify HK failed: ", 16, 0),
            (1, b"TccCarPlay:[HTTPServer] Accepted connection from ", 17, 1),
            (1, b"TccCarPlay:[AirPlay] Control pair-verify ", 18, 1),
            (0, b"iAP2:AC : Recv -> StopLocationInformation", 19, 0),
        ];
        let Some(&(_, _, st, fl)) = T.iter().find(|(k, p, _, _)| match k {
            0 => j == *p,
            1 => sw(j, p),
            _ => gm(j, p),
        }) else {
            return false;
        };
        let (stage, sample, terminal) = (i32::from(st), fl & 1 != 0, fl & 2 != 0);
        let mut port = 0i32;
        if stage == 2 {
            let p = after_last(l.msg, b" port ");
            if !diag_int(p, 1, 65535) {
                return false;
            }
            port = num(p);
        }
        let sec = clock_secs(l.clock);
        if stage == 1 {
            self.cp_boot_seq += 1;
            self.cp_boot_start = sec;
            l.date.clone_into(&mut self.cp_boot_date);
            self.cp_boot_port = 0;
            self.cp_boot_sampled = 0;
            self.cp_boot_seen = 0;
            self.cp_boot_tx = 0;
        } else {
            if self.cp_boot_start < 0 {
                return false;
            }
            let mut el = sec - self.cp_boot_start;
            if l.date != self.cp_boot_date {
                if !(self.cp_boot_start >= 86370 && sec <= 30 && next_date(&self.cp_boot_date, l.date)) {
                    return false;
                }
                el += 86400;
            }
            if !(0..=30).contains(&el) {
                return false;
            }
        }
        if stage == 2 {
            self.cp_boot_port = port;
        }
        self.cp_boot_tcp = 0;
        self.cp_boot_tables = 0;
        let bit = 1i32 << stage;
        self.cp_boot_seen |= bit;
        if self.memory.is_none() && sample && self.cp_boot_port > 0 && self.cp_boot_sampled & bit == 0 {
            self.cp_boot_sockets();
            self.cp_boot_sampled |= bit;
        }
        let mut o = b"cpnet v=1 seq=".to_vec();
        for (k, v) in [
            (&b""[..], self.cp_boot_seq),
            (b" stage=", stage),
            (b" port=", self.cp_boot_port),
            (b" tables=", self.cp_boot_tables),
            (b" tcp=", self.cp_boot_tcp),
        ] {
            o.extend_from_slice(k);
            put(&mut o, v);
        }
        self.out = o;
        if terminal {
            let s = self.cp_boot_seen;
            let why = if s & (1 << 9 | 1 << 16) != 0 {
                4
            } else if s & (1 << 19) != 0 {
                5
            } else if s & (1 << 6 | 1 << 7 | 1 << 17 | 1 << 18) == 0 {
                1
            } else if s & (1 << 7 | 1 << 17 | 1 << 18) == 0 {
                2
            } else if s & (1 << 17 | 1 << 18) == 0 {
                3
            } else {
                6
            };
            for (k, v) in [(&b" fail="[..], why), (b" tx=", self.cp_boot_tx), (b" prev=", self.cp_boot_prev_fail), (b" seen=", self.cp_boot_seen)] {
                self.out.extend_from_slice(k);
                put(&mut self.out, v);
            }
            if self.cp_boot_tx > 0 {
                self.cp_boot_prev_fail = why;
            }
            self.cp_boot_start = -1;
        }
        true
    }

    fn cp_link_begin(&mut self, l: &Ln) {
        if self.cpl_gen >= 999999 {
            self.cpl_gen = 0;
        }
        self.cpl_gen += 1;
        self.cpl_active = 1;
        self.cpl_last = 0;
        self.cpl_origin = -1;
        self.cpl_count = [0; 21];
        self.cpl_first = std::array::from_fn(|_| B::new());
        self.cpl_end = std::array::from_fn(|_| B::new());
        if self.memory.is_none() {
            self.cpl_origin = uptime_secs().unwrap_or(-1);
        }
        self.cpl_ms = millis(l.stamp);
        self.cp_route_first = 0;
        self.cpl_min.clear();
        self.cpl_rows = 0;
        self.live_dirty = true;
    }

    fn cp_link_sample(&mut self, l: &Ln, ev: i32, val: i32) -> bool {
        let mut elapsed = -1i32;
        if self.memory.is_some() {
            let age = millis(l.stamp) - self.cpl_ms;
            if (0..=60_000).contains(&age) { elapsed = age / 1000; }
        } else if let Some(up) = uptime_secs() {
            if self.cpl_origin >= 0 && up >= self.cpl_origin {
                elapsed = up - self.cpl_origin;
            }
        }
        let minute = l.stamp.get(..11.min(l.stamp.len())).unwrap_or_default().to_vec();
        let i = usize::try_from(ev).unwrap_or(0).min(20);
        let mut count = self.cpl_count[i];
        if count == 0 {
            self.cpl_first[i] = nb(elapsed);
        }
        if count < 999999 {
            count += 1;
        }
        self.cpl_count[i] = count;
        self.cpl_end[i] = nb(elapsed);
        self.cpl_last = ev;
        self.live_dirty = true;
        if matches!(ev, 1 | 4 | 5 | 6 | 9 | 10 | 11 | 12 | 13 | 15 | 16 | 17 | 18 | 19) {
            let mut f = B::new();
            for (k, v) in [(&b""[..], self.cpl_gen), (b",", ev), (b",", val), (b",", elapsed), (b",", count)] {
                f.extend_from_slice(k);
                put(&mut f, v);
            }
            self.cpl_fault = f;
        }
        if self.cpl_min != minute {
            self.cpl_min = minute;
            self.cpl_rows = 0;
        }
        if self.cpl_rows >= 32 && count > 1 {
            return false;
        }
        self.cpl_rows += 1;
        let mut o = b"cplink v=1 gen=".to_vec();
        put(&mut o, self.cpl_gen);
        for (k, v) in [(&b" ev="[..], ev), (b" value=", val)] {
            o.extend_from_slice(k);
            put(&mut o, v);
        }
        o.extend_from_slice(b" first=");
        o.extend_from_slice(&self.cpl_first[i]);
        for (k, v) in [(&b" last="[..], elapsed), (b" count=", count)] {
            o.extend_from_slice(k);
            put(&mut o, v);
        }
        self.cpl_line = o;
        true
    }

    fn cp_link_observe(&mut self, l: &Ln) -> bool {
        let Some((ev, val)) = cp_link_event(l.tag, l.msg) else { return false };
        if self.cpl_active == 0 {
            if crate::is_one_of(l.tag, &[b"TccCarPlay", b"CarPlay_", b"CarPlayService"]) {
                self.cp_link_begin(l);
            } else {
                return false;
            }
        }
        self.cp_link_sample(l, ev, val)
    }

    fn cp_active_line(&mut self, l: &Ln) -> bool {
        if !self.live_row { return false; }
        if l.tag == b"CarPlay_" && sw(l.msg, b"[ u ] onRouteGuidanceUpdate => mDistanceToNextManeuver ") {
            if !(self.cpl_active == 1 && self.cp_route_first == 0) {
                return false;
            }
            let meters = after_last(l.msg, b" ");
            if !diag_int(meters, 1, 999999) {
                return false;
            }
            let mut d = millis(l.stamp) - self.cpl_ms;
            if d < 0 {
                d += 86_400_000;
            }
            self.cp_route_first = 1;
            let mut o = b"cproute v=1 gen=".to_vec();
            put(&mut o, self.cpl_gen);
            o.extend_from_slice(b" first_ms=");
            put(&mut o, d);
            self.out = o;
            return true;
        }
        if !self.cp_link_observe(l) {
            return false;
        }
        self.out.clone_from(&self.cpl_line);
        true
    }

    fn cp_native_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        let e = if sw(m, b"[ CarPlayService ] connectCarPlay() TccCarPlayNativeMethod_ConnectCarPlay() : ") {
            1
        } else if sw(m, b"[ CarPlayService ] connectCarPlay() reregisterBonjourRecord : ") {
            5
        } else if sw(m, b"[ CarPlayService ] TccCarPlayNativeMethod_ReregisterBonjourRecord() : ") {
            6
        } else {
            return false;
        };
        const R: [&[u8]; 21] = [
            b"OK", b"ERROR", b"ALREADY_IN_USE", b"BUFFER_OVER_RUN", b"BUFFER_UNDER_RUN", b"CREATE_SCREEN_FAILED", b"CREATE_THREAD_FAILED",
            b"DEFINES_VERSION_MISMATCHED", b"HEADER_VERSION_MISMATCHED", b"INVALID_ARGUMENT", b"INVALID_HANDLE", b"INVALID_SESSION", b"IS_NOT_STARTED",
            b"IS_NOT_TCC", b"NOT_ENOUGH_MEMORY", b"NOT_FOUND", b"NOT_IN_USE", b"NOT_INITIALIZED", b"NOT_READY", b"NOT_SUPPORTED", b"UNKNOWN_ERROR",
        ];
        let r = after_last(m, b" : ");
        match R.iter().position(|x| *x == r) {
            Some(i) => self.se(15, e, i as i32, 0, 0),
            None => false,
        }
    }

    fn cp_system_line(&mut self, l: &Ln) -> bool {
        let Some(b) = l.msg.strip_prefix(b"[ CarPlayService ] ") else { return false };
        if let Some((event, detail, _)) = crate::incident::cp_display(b) {
            return self.se(2, event, detail, 0, 0);
        }
        let simple: [(&[u8], i32, i32, i32); 18] = [
            (b"onSessionCreated()", 2, 1, 0),
            (b"onSessionInitialized()", 2, 2, 0),
            (b"onSessionFailed()", 2, 3, 0),
            (b"onAudioInputDeviceOpen()", 2, 6, 1),
            (b"onAudioInputDeviceClose()", 2, 6, 0),
            (b"onAudioOutputDeviceOpen()", 2, 7, 1),
            (b"onAudioOutputDeviceClose()", 2, 7, 0),
            (b"receiver.onReceive() android.hardware.usb.action.CARPLAY_DEVICE_ATTACHED", 3, 7, 1),
            (b"receiver.onReceive() android.hardware.usb.action.CARPLAY_DEVICE_DETACHED", 3, 7, 0),
            (b"connectCarPlay()", 2, 10, 0),
            (b"disconnectCarPlay()", 2, 11, 0),
            (b"startCarPlay()", 2, 12, 0),
            (b"stopCarPlay()", 2, 13, 0),
            (b"onScreenStarted()", 2, 14, 1),
            (b"onScreenStopped()", 2, 14, 0),
            (b"onScreenTimeout()", 2, 15, 0),
            (b"", 0, 0, 0),
            (b"", 0, 0, 0),
        ];
        for (t, d, e, a) in simple.iter().take(16) {
            if b == *t {
                if *e == 3 && *d == 2 {
                    self.cp_boot_start = -1;
                }
                return self.se(*d, *e, *a, 0, 0);
            }
        }
        if ps(b, b"onSessionStarted() : transportType(", b")") {
            let n = chop_end(chop(b, b"onSessionStarted() : transportType("), b")");
            if !diag_int(n, 0, 2) {
                return false;
            }
            self.cp_boot_start = -1;
            self.cp_boot_prev_fail = 0;
            return self.se(2, 4, num(n), 0, 0);
        }
        if ps(b, b"onSessionFinalized() : transportType(", b")") {
            let n = chop_end(chop(b, b"onSessionFinalized() : transportType("), b")");
            return diag_int(n, 0, 2) && self.se(2, 5, num(n), 0, 0);
        }
        if gm(b, b"onAudioStreamStart() : streamType(*) audioType(*) sampleRate(*)") {
            let r = chop(b, b"onAudioStreamStart() : streamType(");
            let a = before(r, b") audioType(");
            let r = after(r, b") audioType(");
            let bb = before(r, b") sampleRate(");
            let c = chop_end(after(r, b") sampleRate("), b")");
            if !matches!(a, b"100" | b"101" | b"102") || !diag_int(bb, 0, 5) || !matches!(c, b"8000" | b"16000" | b"24000" | b"32000" | b"44100" | b"48000") {
                return false;
            }
            if b != cat(&[b"onAudioStreamStart() : streamType(", a, b") audioType(", bb, b") sampleRate(", c, b")"]).as_slice() {
                return false;
            }
            return self.se(2, 8, num(a), num(bb), num(c));
        }
        if ps(b, b"onAudioStreamStop() : streamType(", b")") {
            let n = chop_end(chop(b, b"onAudioStreamStop() : streamType("), b")");
            return matches!(n, b"100" | b"101" | b"102") && self.se(2, 9, num(n), 0, 0);
        }
        false
    }

    fn mount_system_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if !gm(m, b"volume state changed for * (* -> *)") {
            return false;
        }
        let r = chop(m, b"volume state changed for ");
        let path = before(r, b" (");
        if !(gm(path, b"/storage/usb[012]") || gm(path, b"/mnt/media_rw/usb[012]")) {
            return false;
        }
        let slot = num(path.get(path.len() - 1..).unwrap_or_default());
        let states = chop_end(after(r, b" ("), b")");
        let (old, new) = (before(states, b" -> "), after(states, b" -> "));
        if m != cat(&[b"volume state changed for ", path, b" (", old, b" -> ", new, b")"]).as_slice() {
            return false;
        }
        const V: [&[u8]; 10] = [b"null", b"removed", b"unmounted", b"checking", b"nofs", b"mounted", b"mounted_ro", b"shared", b"unmountable", b"bad_removal"];
        let (Some(a), Some(b)) = (V.iter().position(|x| *x == old), V.iter().position(|x| *x == new)) else { return false };
        self.se(3, 8, slot, a as i32, b as i32)
    }

    fn bt_system_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        let (dev, st, ev) = if gm(m, b"Connection state *: *->*") {
            let r = chop(m, b"Connection state ");
            (before_last(r, b": "), after_last(r, b": "), 1)
        } else if gm(m, b"A2DP Playing state : device: * State:*->*") {
            let r = chop(m, b"A2DP Playing state : device: ");
            (before_last(r, b" State:"), after_last(r, b" State:"), 2)
        } else {
            return false;
        };
        if !(dev.len() == 17 && mac_at(dev)) {
            return false;
        }
        let (a, b) = (before(st, b"->"), after(st, b"->"));
        if st != cat(&[a, b"->", b]).as_slice() {
            return false;
        }
        if ev == 1 {
            if !(diag_int(a, 0, 3) && diag_int(b, 0, 3)) {
                return false;
            }
        } else if !matches!(cat(&[a, b":", b]).as_slice(), b"10:10" | b"10:11" | b"11:10" | b"11:11") {
            return false;
        }
        self.se(4, ev, num(a), num(b), 0);
        self.bt_dev(l, 4, ev);
        true
    }
}

fn next_date(a: &[u8], b: &[u8]) -> bool {
    let (m, d, m2, d2) = (super::shared::sub_num(a, 0, 2), super::shared::sub_num(a, 3, 2), super::shared::sub_num(b, 0, 2), super::shared::sub_num(b, 3, 2));
    if m == m2 {
        return d2 == d + 1;
    }
    if !(d2 == 1 && m2 == m % 12 + 1) {
        return false;
    }
    matches!((m, d), (1, 31) | (2, 28) | (2, 29) | (3, 31) | (4, 30) | (5, 31) | (6, 30) | (7, 31) | (8, 31) | (9, 30) | (10, 31) | (11, 30) | (12, 31))
}

fn btcm_bool(s: &[u8]) -> Option<i32> {
    match s {
        b"true" => Some(1),
        b"false" => Some(0),
        _ => None,
    }
}

impl BasicFilter {
    fn btcm_system_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if let Some(v) = m.strip_prefix(b"<> preConditionCheckForConnectSpp = ") {
            let Some(b) = btcm_bool(v) else { return false };
            return self.se(18, 1, b, 0, 0);
        }
        if let Some(n) = m.strip_prefix(b"<> btcmGetCountConnectedDevices:: ") {
            return diag_int(n, 0, 2) && self.se(18, 2, num(n), 0, 0);
        }
        if pm(m, b"<> btcmSppConnect :: device is ", b"vendor id = ") {
            let n = after_last(m, b"vendor id = ");
            if !diag_int(n, 0, 65535) {
                return false;
            }
            self.se(18, 3, num(n), i32::from(num(n) == 76), 0);
            self.bt_dev(l, 18, 3);
            return true;
        }
        for (p, e) in [(&b"<> btcmOnlyHfpDisconnect::: "[..], 4i32), (b"<> btcmOnlyHfpConnect::: ", 5)] {
            if pm(m, p, b", ") {
                let Some(b) = btcm_bool(after_last(m, b", ")) else { return false };
                self.se(18, e, b, 0, 0);
                self.bt_dev(l, 18, e);
                return true;
            }
        }
        if let Some(n) = m.strip_prefix(b"<> sendHFPConnectRequestForSppOpen = ") {
            return diag_int(n, 0, 65535) && self.se(18, 6, num(n), 0, 0);
        }
        if pm(m, b"<> btcmSetConnectedSppDev :: device is ", b" status = ") {
            let n = after_last(m, b" status = ");
            if !diag_int(n, 0, 65535) {
                return false;
            }
            self.se(18, 8, num(n), 0, 0);
            self.bt_dev(l, 18, 8);
            return true;
        }
        if sw(m, b"<> device will disconnect so spp also Close - ") {
            self.se(18, 9, 0, 0, 0);
            self.bt_dev(l, 18, 9);
            return true;
        }
        if gm(m, b"<> handleBtcmReceivedEvent::: HFP-ACTION_CONNECTION_STATE_CHANGED - *, N: *, P:*, R: *")
            || gm(m, b"<> handleBtcmReceivedEvent::: A2DP-ACTION_CONNECTION_STATE_CHANGED - *, N: *, P:*, R: *")
            || gm(m, b"<> handleBtcmReceivedEvent::: AVRCP-ACTION_CONNECTION_STATE_CHANGED - *, N: *, P:*, R: *")
        {
            let t = if has(m, b" HFP-") {
                10
            } else if has(m, b" A2DP-") {
                11
            } else {
                12
            };
            let r = after_last(m, b", N: ");
            let n = before(r, b", P:");
            let r = after(r, b", P:");
            let p = before(r, b", R: ");
            let rr = after(r, b", R: ");
            if !(diag_int(n, 0, 3) && diag_int(p, 0, 3) && diag_int(rr, 0, 255)) {
                return false;
            }
            self.se(18, t, num(n), num(p), num(rr));
            self.bt_dev(l, 18, t);
            return true;
        }
        if sw(m, b"<> btcmSppDisconnect :: device is ") {
            self.se(18, 13, 0, 0, 0);
            self.bt_dev(l, 18, 13);
            return true;
        }
        if gm(m, b"<BTCM> btcmSetupConnectivityConnectionStatus: Type = *, reason = *, Status = *, Address = *") {
            let r = chop(m, b"<BTCM> btcmSetupConnectivityConnectionStatus: Type = ");
            let t = before(r, b", reason = ");
            let r = after(r, b", reason = ");
            let rr = before(r, b", Status = ");
            let r = after(r, b", Status = ");
            let s = before(r, b", Address = ");
            if !(diag_int(t, 0, 255) && diag_int(rr, 0, 255)) {
                return false;
            }
            let Some(b) = btcm_bool(s) else { return false };
            self.se(18, 14, num(t), num(rr), b);
            self.bt_dev(l, 18, 14);
            return true;
        }
        if let Some(v) = m.strip_prefix(b"<> btcmNotifyBusyStatus: ") {
            let Some(b) = btcm_bool(v) else { return false };
            return self.se(18, 15, b, 0, 0);
        }
        let fixed: [(&[u8], i32, i32, i32); 7] = [
            (b"<> isAvailableService: false", 16, 0, 0),
            (b"<> btcmSetHiddenMode: SCAN_MODE_NONE", 17, 0, 0),
            (b"<> btcmSetConnectableMode: SCAN_MODE_CONNECTABLE", 17, 1, 0),
            (b"<> btcmSetConnectableMode: It's cannot by FACTORY RESET", 17, 1, 1),
            (b"<> btcmSetConnectableMode: It's cannot by NOT ACCON", 17, 1, 2),
            (b"<> btcmSetConnectableMode: It's cannot by VIVS", 17, 1, 3),
            (b"", 0, 0, 0),
        ];
        for (t, e, a, b) in fixed.iter().take(6) {
            if m == *t {
                return self.se(18, *e, *a, *b, 0);
            }
        }
        if sw(m, b"<> btcmSetDiscoverableMode: SCAN_MODE_CONNECTABLE_DISCOVERABLE::: ") {
            return self.se(18, 17, 2, 0, 0);
        }
        if pm(m, b"<> btcmDisconnect::: ", b", ") {
            let Some(b) = btcm_bool(after_last(m, b", ")) else { return false };
            self.se(18, 20, b, 0, 0);
            self.bt_dev(l, 18, 20);
            return true;
        }
        false
    }

    fn btcm_sm_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        const P: &[u8] = b"<> isPossibleStartConnection: AUTO_CONNECTION_";
        const T: [(&[u8], i32, i32); 7] = [
            (b"NOT_AVAILABLE_AND_HIDDEN -- 2 devices are connected", 3, 1),
            (b"NOT_AVAILABLE_AND_HIDDEN -- CarPlay is connected. There is one connected device.", 3, 2),
            (b"AVAILABLE -- CarPlay is connected. There is no connected device and there is BT Audio supported device", 1, 3),
            (b"AVAILABLE -- There is one connected device but there is available connection.", 1, 4),
            (b"AVAILABLE -- There is no connected device", 1, 5),
            (b"NOT_AVAILABLE_AND_CONNECTABLE -- There is one connected device but also no more available device", 2, 6),
            (b"NOT_AVAILABLE_AND_CONNECTABLE -- There is no connected device but also no more available device", 2, 7),
        ];
        if let Some(r) = m.strip_prefix(P) {
            if let Some((_, a, b)) = T.iter().find(|(t, _, _)| *t == r) {
                return self.se(18, 18, *a, *b, 0);
            }
        }
        for (p, ok) in [(&b"<BTCM> Bluetooth Connection is successed to ("[..], 1i32), (b"<BTCM> Bluetooth Connection is failed to (", 0)] {
            if pm(m, p, b" from ") {
                let t = match after_last(m, b" from ") {
                    part if part == b"BTCMSM_TYPE_CON_INCOMING" => 1,
                    part if part == b"BTCMSM_TYPE_CON_OUTGOING" => 2,
                    part if part == b"BTCMSM_TYPE_CON_AUTO" => 3,
                    part if part == b"BTCMSM_TYPE_CON_CALL_ONLY" => 4,
                    part if part == b"BTCMSM_TYPE_CON_AUDIO_ONLY" => 5,
                    part if part == b"BTCMSM_TYPE_CON_LINKLOSS" => 6,
                    part if part == b"BTCMSM_TYPE_CON_CHECKING" => 7,
                    part if part == b"BTCMSM_TYPE_UNKNOWN" => 0,
                    _ => return false,
                };
                self.se(18, 19, t, ok, 0);
                self.bt_dev(l, 18, 19);
                return true;
            }
        }
        false
    }

    fn focus_system_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if sw(m, b"AudioFocus  requestAudioFocus() from ") {
            return self.se(5, 1, 0, 0, 0);
        }
        if sw(m, b"AudioFocus  abandonAudioFocus() from ") {
            return self.se(5, 2, 0, 0, 0);
        }
        m == b"AudioFocus DOA client for requestAudioFocus(), aborting." && self.se(5, 3, 0, 0, 0)
    }

    fn aa_pp_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        const T: [(&[u8], i32, i32); 12] = [
            (b"WirelessExplorer : [AA >> PP] Wireless ==> Connecting, name: ", 2, 1),
            (b"WirelessExplorer : [AA >> PP] Wireless ==> Start Info, name: ", 2, 2),
            (b"WirelessExplorer : [AA >> PP] Wireless ==> Add Info, name: ", 2, 3),
            (b"WirelessExplorer : [AA >> PP] Wireless ==> Update Info, name: ", 2, 4),
            (b"WirelessExplorer : [AA >> PP] Wireless ==> Connected Info, name: ", 2, 5),
            (b"WirelessExplorer : [AA >> PP] Wireless ==> Connect Status re-update, name: ", 2, 6),
            (b"WirelessExplorer : [AA >> PP] Wireless ==> NOT Support Info, name: ", 2, 7),
            (b"WirelessExplorer : [AA >> PP] Wireless ==> RFCOMM Disconnect Info, name: ", 2, 8),
            (b"GalReceiverService : [AA >> PP] Wireless ==> Disconnected Send, name: ", 2, 9),
            (b"GalReceiverService : [AA >> PP] USB ==> Connecting Send, name: ", 1, 1),
            (b"GalReceiverService : [AA >> PP] USB ==> Connected Send, name: ", 1, 5),
            (b"GalReceiverService : [AA >> PP] USB ==> Disconnected Send, name: ", 1, 9),
        ];
        match T.iter().find(|(p, _, _)| sw(m, p)) {
            Some((_, a, b)) => self.se(3, 7, *a, *b, 0),
            None => false,
        }
    }

    fn pp_system_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if !pm(m, b"[ ", b" ] ") {
            return false;
        }
        let cls = before(chop(m, b"[ "), b" ] ");
        if cls.is_empty() || !cls.iter().all(|&c| c.is_ascii_alphanumeric() || c == b'_') {
            return false;
        }
        let b = after(m, b" ] ");
        // These broadcasts describe different UI journeys. Preserve a
        // deliberate device choice and the stock disconnect notice alike.
        match b {
            part if part == b"WirelessPhoneProjectionReceiver Action is: com.daudio.app.PhoneProjection.Wireless.GLOBAL_POPUP" =>
                return self.se(6, 44, 1, 0, 0),
            part if part == b"PhoneProjectionPopupReceiver Action is : com.daudio.app.PhoneProjection.COMMON_POPUP" =>
                return self.se(6, 44, 2, 0, 0),
            part if part == b"=====>> ACTION_SHOW_COMMON_POPUP, popup type is  <<=====4" => return self.se(6, 44, 2, 4, 0),
            part if part == b"isAllDeviceSettingsOff: true" => return self.se(6, 45, 1, 0, 0),
            part if part == b"isAllDeviceSettingsOff: false" => return self.se(6, 45, 0, 0, 0),
            _ => {}
        }
        const SIMPLE: [(&[u8], i32, i32); 32] = [
            (b"isCarPlayConnected is true", 1, 1),
            (b"isAndroidAutoConnected is true", 1, 2),
            (b"isMirrorLinkConnected is true", 1, 4),
            (b"isCarLifeConnected is true", 1, 8),
            (b"connectivityConnectPPHandler isConnectivityActivated return true", 2, 0),
            (b"connectivityConnectAnotherDevice()", 3, 0),
            (b"sendDisconnectPPFromBT()", 4, 0),
            (b"sendDisconnectPPFromBT() btAddress, deviceSerial is Null", 4, 1),
            (b"sendConnectPPFromBT()", 5, 0),
            (b"sendConnectPPFromBT() btAddress, deviceSerial is Null", 5, 1),
            (b"HANDLER_PHONEPROJECTION_CONNECT", 6, 0),
            (b"HANDLER_PHONEPROJECTION_DISCONNECT", 7, 0),
            (b"HANDLER_CONNECTION_TIMEOUT", 21, 0),
            (b"connectivityConnectPPHandler Not Ready TRANSFER_UNKNOWN", 11, 0),
            (b"onReceive() - com.telechips.android.iap2.start", 20, 1),
            (b"onReceive() - com.telechips.android.iap2.finish", 20, 2),
            (b"onReceive() - com.telechips.android.gpm.start", 20, 3),
            (b"onReceive() - com.telechips.android.gpm.finish", 20, 4),
            (b"onReceive() - com.daudio.app.dipo.start", 20, 5),
            (b"onReceive() - com.daudio.app.dipo.finish", 20, 6),
            (b"connectivitySppConnect", 22, 0),
            (b"checkConnectionDevice mStatus == null", 25, 0),
            (b"showWirelessConnectingPopup", 27, 0),
            (b"connectivityCloseConnectionTimeoutDialog()", 30, 0),
            (b"broadcast action = com.daudio.app.PhoneProjection.Wireless.SEND_CONNECTION_PHONEPROJECTION", 36, 1),
            (b"broadcast action = com.android.app.PhoneProjection.CP_FIRST_CONNECTED", 36, 2),
            (b"broadcast action = com.daudio.app.PhoneProjection.Wireless.connection_timeout", 36, 3),
            (b"broadcast action = android.bluetooth.device.action.START_SPP_CONNECT_FOR_CONNECTIVITY", 36, 4),
            (b"", 0, 0),
            (b"", 0, 0),
            (b"", 0, 0),
            (b"", 0, 0),
        ];
        if let Some((_, e, a)) = SIMPLE.iter().take(28).find(|(t, _, _)| *t == b) {
            return self.se(6, *e, *a, 0, 0);
        }
        let r255 = |v: &[u8]| ranged(v, -1, 255);
        let pb = btcm_bool;
        // `'pre'*'mid'*'end'` 두 값 형태.
        let two = |pre: &[u8], mid: &[u8]| -> Option<(B, B)> {
            if !(sw(b, pre) && ew(b, b"]") && has(b.get(pre.len()..).unwrap_or_default(), mid)) {
                return None;
            }
            let r = chop(b, pre);
            Some((before(r, mid).to_vec(), chop_end(after(r, mid), b"]").to_vec()))
        };
        if let Some((a, c)) = two(b"connectivityDisconnectPPHandler mPPType[", b"], trans[") {
            return r255(&a) && r255(&c) && self.se(6, 8, num(&a), num(&c), 0);
        }
        if pm(b, b"disconnectPP ppType = ", b", transferType = ") {
            let r = chop(b, b"disconnectPP ppType = ");
            let (a, c) = (before(r, b", transferType = "), after(r, b", transferType = "));
            return r255(a) && r255(c) && self.se(6, 9, num(a), num(c), 0);
        }
        if sw(b, b"[IMP.] [PP -> AA] connectPP ppType = ") || sw(b, b"[IMP.] [PP -> CP] connectPP ppType = ") {
            let a = if has(b, b"-> AA") { 2 } else { 1 };
            let r = after(b, b"ppType = ");
            let n = r.iter().take_while(|c| c.is_ascii_digit() || **c == b'-').count();
            let v = r.get(..n).unwrap_or_default();
            return r255(v) && self.se(6, 10, a, num(v), 0);
        }
        if ps(b, b"connectivityConnectPPHandler Not Ready mTransferType[", b"]") {
            let a = chop_end(chop(b, b"connectivityConnectPPHandler Not Ready mTransferType["), b"]");
            return r255(a) && self.se(6, 11, 1, num(a), 0);
        }
        if let Some(a) = b.strip_prefix(b"setDisconnectReason : ") {
            return ranged(a, -1, 65535) && self.se(6, 12, num(a), 0, 0);
        }
        if pm(b, b"sendMessageToHandler what = ", b" result:") {
            let r = chop(b, b"sendMessageToHandler what = ");
            let a = before(r, b" result:");
            let Some(v) = pb(after(r, b" result:")) else { return false };
            return r255(a) && self.se(6, 13, num(a), v, 0);
        }
        if let Some(a) = b.strip_prefix(b"removeMessageFromHandler what = ") {
            return r255(a) && self.se(6, 14, num(a), 0, 0);
        }
        if gm(b, b"requestWLDeviceConnectStatusUpdate \\[*], connectStatus (*), transferType = *") {
            let r = after_last(b, b"], connectStatus (");
            let (a, c) = (before(r, b"), transferType = "), after(r, b"), transferType = "));
            return ranged(a, -1, 15) && r255(c) && self.se(6, 15, num(a), num(c), 0);
        }
        for (pre, e) in [(&b"sendTimeOutTimer ppType["[..], 16i32), (b"updateDeviceWPPDeviceStatusInfo nConnect [", 17)] {
            if ps(b, pre, b"]") {
                let a = chop_end(chop(b, pre), b"]");
                return r255(a) && self.se(6, e, num(a), 0, 0);
            }
        }
        if let Some(v) = b.strip_prefix(b"onBTCMBusyStatusChanged isBusy = ") {
            let Some(v) = pb(v) else { return false };
            return self.se(6, 18, v, 0, 0);
        }
        if sw(b, b"requestWLDeviceConnectStatusUpdate WirelessPPUtils.getDeletingStatus() = ") {
            let a = after(b, b"getDeletingStatus() = ");
            return r255(a) && self.se(6, 19, num(a), 0, 0);
        }
        if let Some((a, c)) = two(b"connectivitySppConnect userType[", b"], autoConnection[") {
            return r255(&a) && r255(&c) && self.se(6, 23, num(&a), num(&c), 0);
        }
        if let Some((a, c)) = two(b"checkConnectionDevice same device isReady[", b"], transferType[") {
            return r255(&a) && r255(&c) && self.se(6, 24, num(&a), num(&c), 0);
        }
        if let Some((a, c)) = two(b"checkConnectionDevice same device ppType[", b"], isInitPopup[") {
            if !r255(&a) {
                return false;
            }
            let Some(v) = pb(&c) else { return false };
            return self.se(6, 26, num(&a), v, 0);
        }
        if let Some(v) = b.strip_prefix(b"canShowWirelessPopup ret = ") {
            let Some(v) = pb(v) else { return false };
            return self.se(6, 28, v, 0, 0);
        }
        if gm(b, b"connectivityConnectionTimeout() ppType\\[*], tryCount\\[*], timeoutReason\\[*]") {
            let r = chop(b, b"connectivityConnectionTimeout() ppType[");
            let a = before(r, b"], tryCount[");
            let r = after(r, b"], tryCount[");
            let c = before(r, b"], timeoutReason[");
            let d = chop_end(after(r, b"], timeoutReason["), b"]");
            return r255(a) && r255(c) && r255(d) && self.se(6, 29, num(a), num(c), num(d));
        }
        let bools: [(&[u8], i32, i32); 4] = [
            (b"isSppConnected() ret = ", 31, -1),
            (b"onSppConnect() ret = ", 32, 1),
            (b"onSppDisconnect() ret = ", 32, 0),
            (b"onAllKeyForService() CUSTOM PTT Key mKeyLongCheck = ", 33, -1),
        ];
        for (p, e, a) in bools {
            if let Some(v) = b.strip_prefix(p) {
                let Some(v) = pb(v) else { return false };
                return if a < 0 { self.se(6, e, v, 0, 0) } else { self.se(6, e, a, v, 0) };
            }
        }
        if let Some(a) = b.strip_prefix(b"<======= showAlertDialog Start =======> isPopupType = ") {
            return r255(a) && self.se(6, 34, num(a), 0, 0);
        }
        if sw(b, b"onClick mTextView.getText().toString() = ") {
            return self.se(6, 35, 0, 0, 0);
        }
        if b == b"onPause() finish Activity" {
            let a = match cls {
                part if part == b"WirelessAlertDialogActivity" => 1,
                part if part == b"AlertDialogActivity" => 2,
                _ => return false,
            };
            return self.se(6, 37, a, 0, 0);
        }
        if let Some(a) = b.strip_prefix(b"sendConnectPP mType = ") {
            return r255(a) && self.se(6, 39, num(a), 0, 0);
        }
        if let Some(a) = b.strip_prefix(b"sendConnectPP Not Ready transferType = ") {
            return r255(a) && self.se(6, 40, num(a), 0, 0);
        }
        if let Some(v) = b.strip_prefix(b"sendConnectPP not ready isExsistBTDevice() = ") {
            let Some(v) = pb(v) else { return false };
            return self.se(6, 41, v, 0, 0);
        }
        if gm(b, b"requestWLDeviceReadyStatusUpdate \\[*], Ready (*)") {
            let a = chop_end(after_last(b, b"], Ready ("), b")");
            return r255(a) && self.se(6, 42, num(a), 0, 0);
        }
        if gm(b, b"connectivityConnectPP ppType\\[*], Init\\[*], Auto\\[*], OnOff\\[*]") {
            let r = chop(b, b"connectivityConnectPP ppType[");
            let a = before(r, b"], Init[");
            let r = after(r, b"], Init[");
            let bb = before(r, b"], Auto[");
            let r = after(r, b"], Auto[");
            let c = before(r, b"], OnOff[");
            let d = chop_end(after(r, b"], OnOff["), b"]");
            if !r255(a) {
                return false;
            }
            let (Some(x), Some(y), Some(z)) = (pb(bb), pb(c), pb(d)) else { return false };
            return self.se(6, 43, num(a), x, y + 2 * z);
        }
        false
    }

    fn aabt_clock(l: &Ln) -> Option<i32> {
        let c = l.clock;
        let h = before(c, b":");
        let f = after(c, b":");
        let m = before(f, b":");
        let s = after(f, b":");
        let ms = after(s, b".");
        let s = before(s, b".");
        let all = cat(&[h, m, s, ms]);
        if !digits(&all) {
            return None;
        }
        Some((num(h) * 3600 + num(m) * 60 + num(s)) * 1000 + num(ms))
    }

    fn aa_gpm_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if let Some(b) = m.strip_prefix(b"GalReceiverService : ") {
            const T: [(&[u8], i32, i32, i32); 12] = [
                (b"[PP >> AA] received USB AA connectPP", 1, 1, 0),
                (b"[PP >> AA] received wireless AA connectPP", 1, 2, 0),
                (b"[PP >> AA] USB connectPP received, but Already Other Session StartWaiting!", 2, 1, 1),
                (b"[PP >> AA] Wireless connectPP received, but Already Other Session StartWaiting!", 2, 2, 1),
                (b"[PP >> AA] connectPP, But Cleaning up the AA wireless connection session, wait 5s...", 2, 1, 2),
                (b"[PP >> AA] connectPP, But Cleaning up the previous AA wireless connection session, wait 5s...", 2, 2, 2),
                (b"[PP >> AA] USB connectPP received, but serialNum is null or Empty!", 2, 1, 3),
                (b"[PP >> AA] Wireelss connectPP received, but address is null or Empty!", 2, 2, 3),
                (b"Not AA Re-connect!, Please unplug and replug USB!", 2, 1, 4),
                (b"current AA start available", 5, 1, 0),
                (b"Already AA Connected, not start connect!", 5, 2, 0),
                (b"Already AA connecting, not start connect!", 5, 3, 0),
            ];
            if let Some((_, e, a, c)) = T.iter().find(|(t, _, _, _)| *t == b) {
                return self.se(12, *e, *a, *c, 0);
            }
            if b == b"Current AA Wireless Connected, but AA Wired Connection ready Swithcing Projection!!" {
                return self.se(12, 5, 4, 0, 0);
            }
            if let Some(a) = b.strip_prefix(b"[PP >> AA] ==> disconnenctPP, connectType: ") {
                return ranged(a, -1, 255) && self.se(12, 3, num(a), 0, 0);
            }
            if let Some(a) = b.strip_prefix(b"==> isStartConnection, mode: ") {
                return ranged(a, -1, 255) && self.se(12, 4, num(a), 0, 0);
            }
            if gm(b, b"==> onDisconnected retry=* errno=* session=*") {
                let r = chop(b, b"==> onDisconnected retry=");
                let a = before(r, b" errno=");
                let r = after(r, b" errno=");
                let e = before(r, b" session=");
                let c = after(r, b" session=");
                let Some(a) = btcm_bool(a) else { return false };
                if !ranged(e, -2147483647, 2147483647) {
                    return false;
                }
                let c = match c {
                    b"USB" => 1,
                    part if part == b"Wireless" => 2,
                    _ => return false,
                };
                if c == 2 {
                    self.aabt_n = 0;
                    self.aabt_start = -1;
                }
                return self.se(12, 6, a, num(e), c);
            }
            return false;
        }
        if sw(m, b"GalConnectionSession : USB << setGpmStatus: ") || sw(m, b"GalConnectionSession : Wireless << setGpmStatus: ") {
            let a = before(chop(m, b"GalConnectionSession : "), b" << ");
            let b = after(m, b"<< setGpmStatus: ");
            if !ranged(b, 0, 6) {
                return false;
            }
            let a = if a == b"USB" { 1 } else { 2 };
            if a == 2 && b == b"6" && self.aabt_start < 0 {
                if let Some(now) = Self::aabt_clock(l) {
                    self.aabt_start = now;
                }
            }
            return self.se(12, 7, a, num(b), 0);
        }
        if let Some(a) = m.strip_prefix(b"GalConnectionManager : <<< setGpmStartMode: ") {
            return ranged(a, 0, 2) && self.se(12, 8, num(a), 0, 0);
        }
        if pm(m, b"GalConnectionManager : current Already AA Starting mode: ", b", request startMode: ") {
            let r = chop(m, b"GalConnectionManager : current Already AA Starting mode: ");
            let (a, b) = (before(r, b", request startMode: "), after(r, b", request startMode: "));
            return ranged(a, 0, 2) && ranged(b, -1, 255) && self.se(12, 9, num(a), num(b), 0);
        }
        false
    }

    fn aa_link_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        const T: [(&[u8], i32, i32, i32); 27] = [
            (b"GalReceiver : pingTimeOutCallback", 13, 1, 0),
            (b"GalConnectionSession : USB << AA Ping TimeOut!!", 13, 3, 1),
            (b"GalConnectionSession : Wireless << AA Ping TimeOut!!", 13, 3, 2),
            (b"GalReceiverService : ==> pingTimeOut, session=USB", 13, 4, 1),
            (b"GalReceiverService : ==> pingTimeOut, session=Wireless", 13, 4, 2),
            (b"WifiTransport : onDisconnectedCallback call onDisconnected", 13, 5, 0),
            (b"GalReceiverService : MSG_REQ_BYEBYE", 13, 6, 0),
            (b"GalReceiver : ByeByeResponse from phone", 13, 7, 0),
            (b"WirelessExplorer : isEnableWirelessConnect(), isReadyWirelessConnect ==> Not Ready!", 13, 9, 0),
            (b"a : isReadyForPairing = true", 14, 2, 1),
            (b"a : isReadyForPairing = false :: Emergency or Valet mode", 14, 2, 0),
            (b"a : isReadyForPairing = false :: MicomPower", 14, 2, 0),
            (b"a : isReadyForPairing = false :: BTCM", 14, 2, 0),
            (b"a : isReadyForPairing = false :: Call", 14, 2, 0),
            (b"a : btcmPhoneProjectionConnectionCompleted", 14, 3, 0),
            (b"a : onBTCMDeviceConnectionEventChanged: EVENT_BTCM_CONNECTED", 14, 4, 1),
            (b"a : onBTCMDeviceConnectionEventChanged: EVENT_BTCM_DISCONNECTED", 14, 4, 0),
            (b"a : ACTION_BTCM_HFP_STATE_CHANGED :: DISCONNECTED", 14, 5, 0),
            (b"a : ACTION_BTCM_HFP_STATE_CHANGED :: CONNECTING", 14, 5, 1),
            (b"a : ACTION_BTCM_HFP_STATE_CHANGED :: CONNECTED", 14, 5, 2),
            (b"BluetoothEndpoint : ==> onPairingRequest", 14, 7, 0),
            (b"a : pairingRequest", 14, 8, 0),
            (b"a : ACTION_BTCM_CONNECTIVITY_POSSIBLE", 14, 9, 0),
            (b"a : A second has been passed from paringRequest. Send Request Delayed Pairing", 14, 10, 0),
            (b"WirelessExplorer : ==> startRfcommNego, Wireless Session init try", 14, 13, 0),
            (b"a : ==> Spp Connection TimeOut occur, but success re-connect!, clear SPP TimeOut!", 14, 14, 0),
            (b"", 0, 0, 0),
        ];
        if let Some((i, &(_, d, e, a))) = T.iter().take(26).enumerate().find(|(_, row)| row.0 == m) {
            // isReadyForPairing = false 네 형태의 b(1..4).
            let b = if (10..=13).contains(&i) { i as i32 - 9 } else { 0 };
            return self.se(d, e, a, b, 0);
        }
        if ps(m, b"GalReceiver : AA ping timed out!! [", b"]ms has been passed.") {
            let a = chop_end(chop(m, b"GalReceiver : AA ping timed out!! ["), b"]ms has been passed.");
            return ranged(a, 0, 2147483647) && self.se(13, 2, num(a), 0, 0);
        }
        if let Some(a) = m.strip_prefix(b"GalReceiver : ByeByeRequest from phone, reason:") {
            return ranged(a, -1, 65535) && self.se(13, 8, num(a), 0, 0);
        }
        if ps(m, b"GalReceiverService : Request Device Address(", b") is not Ready Device!") {
            return self.se(13, 10, 0, 0, 0);
        }
        if pm(m, b"a : btcmSetupConnectivityConnectionStatus connectionStatus = ", b", reason = ") {
            let r = chop(m, b"a : btcmSetupConnectivityConnectionStatus connectionStatus = ");
            let b = after(r, b", reason = ");
            let a = before(r, b",");
            let Some(v) = btcm_bool(a) else { return false };
            if !ranged(b, -1, 65535) {
                return false;
            }
            if v == 0 {
                self.aabt_n = 0;
                self.aabt_start = -1;
                return self.se(14, 1, 0, num(b), 0);
            }
            self.aabt_n += 1;
            let mut ms = -1;
            if self.aabt_start >= 0 {
                if let Some(now) = Self::aabt_clock(l) {
                    ms = now - self.aabt_start;
                    if ms < 0 {
                        ms += 86_400_000;
                    }
                }
            }
            self.se(14, 1, 1, num(b), self.aabt_n);
            self.out.extend_from_slice(b" ms=");
            put(&mut self.out, ms);
            return true;
        }
        if sw(m, b"GalReceiverService : Received ACTION_WIRELESS_SPP_CONNECT_TIMEOUT, address = ") {
            return self.se(14, 11, 0, 0, 0);
        }
        if pm(m, b"GalReceiverService : MSG_SPP_CONNECT_TIMEOUT ==> address: ", b", count: ") {
            let a = after_last(m, b", count: ");
            return ranged(a, -1, 65535) && self.se(14, 12, num(a), 0, 0);
        }
        if pm(m, b"a : onBTCMSppStatusChanged, device: ", b" status: ") {
            let a = after_last(m, b" status: ");
            return ranged(a, -1, 65535) && self.se(14, 6, num(a), 0, 0);
        }
        false
    }

    fn aa_session_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        // Only the two physical favourites when released. No other key data.
        match m {
            part if part == b"GalReceiverService : onAllKeyForService action = 1, flags = 0, keyCode = 279, isViewHandled = false" =>
                return self.se(6, 46, 279, 0, 0),
            part if part == b"GalReceiverService : onAllKeyForService action = 1, flags = 0, keyCode = 294, isViewHandled = false" =>
                return self.se(6, 46, 294, 0, 0),
            _ => {}
        }
        if !has(m, b" : ") {
            return false;
        }
        let cls = before(m, b" : ");
        if cls.is_empty() || !cls.iter().all(|&c| c.is_ascii_alphanumeric() || c == b'_') {
            return false;
        }
        let b = after(m, b" : ");
        const T: [(&[u8], i32, i32); 11] = [
            (b"connectWirelessSession ==> START WIRELESS SESSION", 10, 2),
            (b"USB ==> initSession", 11, 1),
            (b"Wireless ==> initSession", 11, 2),
            (b"==> initConnectSession", 12, 0),
            (b"USB ==> init", 13, 1),
            (b"Wireless ==> init", 13, 2),
            (b"WirelessSession isn't initialized", 14, 0),
            (b"==> rfcommDisconnect, Start Wireless Session and Attached, but rfcommDisconnect", 15, 0),
            (b"MSG_WIFI_TRANSPORT_INIT", 17, 0),
            (b"received \"com.hkmc.intent.action.GPM_CUSTOM_SHORTCUT\", but already AA screen is foreground.", 18, 0),
            (b"", 0, 0),
        ];
        if let Some((_, e, a)) = T.iter().take(10).find(|(t, _, _)| *t == b) {
            return self.se(12, *e, *a, 0, 0);
        }
        if let Some(v) = b.strip_prefix(b"canStartConnection = ") {
            let Some(v) = btcm_bool(v) else { return false };
            return self.se(12, 16, v, 0, 0);
        }
        if let Some(a) = b.strip_prefix(b"MSG_WIFI_TRANSPORT_INIT retu = ") {
            return ranged(a, -2147483647, 2147483647) && self.se(12, 17, 1, num(a), 0);
        }
        false
    }

    fn iap2_shape(&mut self, l: &Ln) -> bool {
        if self.audio_drop {
            return false;
        }
        let n = l.msg.len();
        let i = if n <= 31 {
            0
        } else if n <= 63 {
            1
        } else if n <= 127 {
            2
        } else {
            3
        };
        self.iap2_len[i] += 1;
        let m = l.msg;
        let c = if sw(m, b"iAP2ControlSessionHandleMsg") {
            0
        } else if sw(m, b"iAP2Control") {
            1
        } else if sw(m, b"information reject") || sw(m, b"In identification") {
            2
        } else {
            3
        };
        self.iap2_class[c] += 1;
        false
    }

    fn iap2_native_line(&mut self, l: &mut Ln) -> bool {
        while let Some(shorter) = l.msg.strip_suffix(b" ") {
            l.msg = shorter;
        }
        let m = l.msg;
        let hex = |v: &[u8]| -> Option<i32> {
            if v.is_empty() || v.len() > 4 || !v.iter().all(|&c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c)) || (v.len() > 1 && v.first() == Some(&b'0')) {
                return None;
            }
            Some(v.iter().fold(0i32, |a, &c| a * 16 + (c as char).to_digit(16).unwrap_or(0) as i32))
        };
        if let Some(v) = m.strip_prefix(b"iAP2ControlSessionHandleMsg msgType=0x") {
            let Some(n) = hex(v) else { return false };
            let b = if n == 20996 {
                self.iap2_5204 += 1;
                self.iap2_5204
            } else {
                self.iap2_other += 1;
                self.iap2_other
            };
            let now = cat(&[l.date, b" ", before_last(l.clock, b".")]);
            if self.iap2_at != now {
                self.iap2_at = now;
                self.iap2_sec = 0;
            }
            self.iap2_sec += 1;
            if self.iap2_sec > 20 {
                self.iap2_suppressed += 1;
                self.audio_drop = true;
                return false;
            }
            return self.se(17, 1, n, b, 0);
        }
        if ps(m, b"In identification, Cmd [0x", b"] is rejected by iOS") {
            let a = chop_end(chop(m, b"In identification, Cmd [0x"), b"] is rejected by iOS");
            let Some(n) = hex(a) else { return false };
            return self.se(17, 2, n, 0, 0);
        }
        if pm(m, b"information reject paramId ", b" msgCnt ") {
            let r = chop(m, b"information reject paramId ");
            let (a, b) = (before(r, b" msgCnt "), after(r, b" msgCnt "));
            return diag_int(a, 0, 65535) && diag_int(b, 0, 65535) && self.se(17, 3, num(a), num(b), 0);
        }
        if gm(m, b"information reject param *\\[*]") {
            let r = chop(m, b"information reject param ");
            let b = chop_end(after(r, b"["), b"]");
            let a = before(r, b"[");
            return diag_int(a, 0, 65535) && diag_int(b, 0, 65535) && self.se(17, 5, num(a), num(b), 0);
        }
        if let Some(a) = m.strip_prefix(b"information reject param ") {
            return diag_int(a, 0, 65535) && self.se(17, 4, num(a), 0, 0);
        }
        if gm(m, b"iAP2ControlIden_Reject(*) payloadLen =* itemCnt *") {
            let a = before(chop(m, b"iAP2ControlIden_Reject("), b")");
            if !diag_int(a, 0, 99999) {
                return false;
            }
            let r = after(m, b") payloadLen =");
            let (a, b) = (before(r, b" itemCnt "), after(r, b" itemCnt "));
            return diag_int(a, 0, 65535) && diag_int(b, 0, 65535) && self.se(17, 6, num(a), num(b), 0);
        }
        false
    }

    fn dipo_system_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        for (p, e) in [(&b"isDiPOActivated :"[..], 1i32), (b"isDiPOWireless :", 2)] {
            if let Some(v) = m.strip_prefix(p) {
                let Some(v) = btcm_bool(v) else { return false };
                let vb = nb(v);
                let slot = if e == 1 { &mut self.dipo_active } else { &mut self.dipo_wireless };
                if *slot == vb {
                    return false;
                }
                *slot = vb;
                return self.se(7, e, v, 0, 0);
            }
        }
        false
    }

    fn audio_drop_now(&mut self) -> bool {
        self.audio_drop = true;
        self.audio_suppressed += 1;
        false
    }

    /// `audio_pass`: mode 0 none, 1 sec, 2 ten, 3 change, 4 repeat.
    fn audio_pass(&mut self, l: &Ln, mode: u8, slot: usize, value: &[u8]) -> bool {
        let now = cat(&[l.date, b" ", before_last(l.clock, b".")]);
        let t = match l.tag {
            part if part == b"MicomAudioManager" => 1,
            part if part == b"CarPlay_" => 2,
            part if part == b"GalReceiver" => 3,
            _ => 0,
        };
        if self.audio_cap_at[t] != now {
            self.audio_cap_at[t] = now.clone();
            self.audio_cap_n[t] = 0;
        }
        if self.audio_cap_n[t] >= 20 {
            return self.audio_drop_now();
        }
        let slot = slot.min(self.audio_at.len().saturating_sub(1));
        match mode {
            1 => {
                if self.audio_at[slot] == now {
                    return self.audio_drop_now();
                }
                self.audio_at[slot] = now;
            }
            2 => {
                let s = clock_secs(l.clock);
                if s >= self.audio_ten && s - self.audio_ten < 10 {
                    return self.audio_drop_now();
                }
                self.audio_ten = s;
            }
            3 => {
                if self.audio_val[slot] == value {
                    return self.audio_drop_now();
                }
                self.audio_val[slot] = value.to_vec();
            }
            4 => {
                if self.audio_val[slot] == value && self.audio_at[slot] == now {
                    return self.audio_drop_now();
                }
                self.audio_val[slot] = value.to_vec();
                self.audio_at[slot] = now;
            }
            _ => {}
        }
        self.audio_cap_n[t] += 1;
        true
    }
}

/// `named_value`: `NAME(n)`의 n.
fn named(v: &[u8], hi: i32) -> Option<i32> {
    let n = chop_end(after_last(v, b"("), b")");
    diag_int(n, 0, hi).then(|| num(n))
}

fn focus_request(v: &[u8]) -> Option<i32> {
    if has(v, b"(") {
        let n = named(v, 8)?;
        let name: &[u8] = match n {
            1 => b"GAIN",
            2 => b"GAIN_TRANSIENT",
            3 => b"GAIN_TRANSIENT_MAY_DUCK",
            4 => b"RELEASE",
            _ => b"UNKNOWN",
        };
        return (v == cat(&[name, b"(", &nb(n), b")"]).as_slice()).then_some(n);
    }
    diag_int(v, 0, 8).then(|| num(v))
}

fn focus_state(v: &[u8]) -> Option<i32> {
    if has(v, b"(") {
        let n = named(v, 8)?;
        let name: &[u8] = match n {
            1 => b"GAIN",
            2 => b"GAIN_TRANSIENT",
            3 => b"LOSS",
            4 => b"LOSS_TRANSIENT_CAN_DUCK",
            5 => b"LOSS_TRANSIENT",
            6 => b"GAIN_MEDIA_ONLY",
            7 => b"GAIN_TRANSIENT_GUIDANCE_ONLY",
            _ => b"UNKNOWN",
        };
        return (v == cat(&[name, b"(", &nb(n), b")"]).as_slice()).then_some(n);
    }
    diag_int(v, 0, 8).then(|| num(v))
}

fn audio_type(v: &[u8]) -> Option<i32> {
    if !gm(v, b"*\\(*)") {
        return None;
    }
    let n = named(v, 255)?;
    let name: &[u8] = match n {
        63 => b"AA_VR_AV",
        18 => b"AANAVI",
        17 => b"GSA",
        _ => b"UNKNOWN",
    };
    (v == cat(&[name, b"(", &nb(n), b")"]).as_slice()).then_some(n)
}

fn pkg_enum(v: &[u8]) -> i32 {
    if v.is_empty() || v == b"null" {
        return 0;
    }
    const P: &[u8] = b"com.google.android.projection.sink com.daudio.app.dipo com.mnsoft.navi com.android.bluetooth com.daudio.app.voicememo com.android.rear_care";
    list_pos(P, b' ', v).map_or(7, |i| i as i32 + 1)
}

fn clamp_byte(v: &[u8]) -> Option<i32> {
    let d = chop(v, b"-");
    if !digits(d) || (d.len() > 1 && d.first() == Some(&b'0')) {
        return None;
    }
    Some(if v != d {
        -1
    } else if d.len() > 3 || num(d) > 255 {
        255
    } else {
        num(d)
    })
}

fn micom_client(v: &[u8]) -> i32 {
    if sw(v, b"com.google.android.projection.") {
        1
    } else if sw(v, b"com.daudio.app.dipo") {
        2
    } else if sw(v, b"com.mnsoft.navi") {
        3
    } else {
        7
    }
}

impl BasicFilter {
    fn aa_audio_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if let Some(b) = m.strip_prefix(b"AudioFocusManager : ") {
            if gm(b, b"==> onAudioFocusRequest (MD->HU), request = *\\(*") {
                let Some(n) = focus_request(chop(b, b"==> onAudioFocusRequest (MD->HU), request = ")) else { return false };
                return self.se(1, 3, n, 0, 0);
            }
            if let Some(v) = b.strip_prefix(b"==> setPhoneFocusState (HU->MD), focusState = ") {
                let (c, v) = if let Some(x) = v.strip_suffix(b", unsolicited = false") {
                    (1, x)
                } else if let Some(x) = v.strip_suffix(b", unsolicited = true") {
                    (2, x)
                } else {
                    (0, v)
                };
                let Some(n) = focus_state(v) else { return false };
                return self.se(1, 4, n, 0, c);
            }
            if b == b"requestAudioFocus result = -1" {
                return self.se(1, 5, -1, 0, 0);
            }
            for (p, a) in [(&b"abandonAudioFocus, mGuidanceFocusChangeListener, result = "[..], 1i32), (b"abandonAudioFocus, mVoiceFocusChangeListener, result = ", 2)] {
                if let Some(n) = b.strip_prefix(p) {
                    return diag_int(n, 0, 1) && self.se(1, 8, a, num(n), 0);
                }
            }
            for (p, e) in [(&b"==> startAudio, "[..], 9i32), (b"==> endAudio, ", 10)] {
                if let Some(v) = b.strip_prefix(p) {
                    let Some(n) = audio_type(v) else { return false };
                    return self.audio_pass(l, 0, 0, b"") && self.se(1, e, n, 0, 0);
                }
            }
            if let Some(v) = b.strip_prefix(b"canPhonePlay = ") {
                let Some(v) = btcm_bool(v) else { return false };
                return self.audio_pass(l, 4, 1, &nb(v)) && self.se(1, 11, v, 0, 0);
            }
            for (p, e, slot) in [(&b"isPhonePlayingGuidance = "[..], 12i32, 2usize), (b"isPhonePlayingMusic = ", 13, 3)] {
                if let Some(v) = b.strip_prefix(p) {
                    let Some(v) = btcm_bool(v) else { return false };
                    return self.audio_pass(l, 3, slot, &nb(v)) && self.se(1, e, v, 0, 0);
                }
            }
            if let Some(v) = b.strip_prefix(b"isCarPlayingHighPrioritySound = ") {
                let Some(v) = btcm_bool(before(v, b",")) else { return false };
                return self.audio_pass(l, 3, 4, &nb(v)) && self.se(1, 14, v, 0, 0);
            }
            if sw(b, b"==> requestAudioFocusGainTransient ") {
                return self.audio_pass(l, 0, 0, b"") && self.se(1, 15, 0, 0, 0);
            }
            if b == b"requestAudioFocusGainTransient but isCarPlayingHighPrioritySound state, DO NOTHING!" {
                return self.audio_pass(l, 0, 0, b"") && self.se(1, 15, 1, 0, 0);
            }
            if b == b"tryGetAudioFocus: already AA GAIN AudioFocus, not run tryGetAudioFocus()" {
                return self.audio_pass(l, 1, 5, b"") && self.se(1, 16, 1, 0, 0);
            }
            if b == b"tryGetAudioFocus Request by getPhoneMusicPlayCalling!" {
                return self.audio_pass(l, 1, 6, b"") && self.se(1, 16, 2, 0, 0);
            }
            if gm(b, b"tryGetAudioFocus: [0-9]*") {
                let n = chop(b, b"tryGetAudioFocus: ");
                return diag_int(n, 0, 99999999) && self.audio_pass(l, 1, 7, b"") && self.se(1, 16, 3, num(n), 0);
            }
            if let Some(v) = b.strip_prefix(b"handleAudioFocusGain: FAILED  getFocusedPackageName() ") {
                let p = pkg_enum(v);
                return self.audio_pass(l, 1, 8, b"") && self.se(1, 17, p, 0, 0);
            }
            if let Some(v) = b.strip_suffix(b" has an audio focus.") {
                let p = pkg_enum(v);
                return self.audio_pass(l, 3, 9, &nb(p)) && self.se(1, 18, p, 0, 0);
            }
            if let Some(v) = b.strip_prefix(b"==> onAudioFocusChange AUDIOFOCUS_LOSS_TRANSIENT, mPhoneFocusState = ") {
                let Some(n) = focus_state(v) else { return false };
                return self.audio_pass(l, 0, 0, b"") && self.se(1, 19, n, 0, 0);
            }
            if b == b"sendMusicStartEvent" {
                return self.audio_pass(l, 1, 10, b"") && self.se(1, 20, 0, 0, 0);
            }
            if gm(b, b"MSG_CHK_PLAY !mUtils.isMediaStreamStart() = *, isPhonePlayingMusic() = *, mUtils.isLastMediaStatePlaying() = *") {
                let x = chop(b, b"MSG_CHK_PLAY !mUtils.isMediaStreamStart() = ");
                let y = after(x, b", isPhonePlayingMusic() = ");
                let x = before(x, b",");
                let z = after(y, b", mUtils.isLastMediaStatePlaying() = ");
                let y = before(y, b",");
                let (Some(x), Some(y), Some(z)) = (btcm_bool(x), btcm_bool(y), btcm_bool(z)) else { return false };
                return self.audio_pass(l, 1, 11, b"") && self.se(1, 21, x, y, z);
            }
            if gm(b, b"MSG_TRY_GET_AUDIOFOCUS: [0-9]*") {
                let n = chop(b, b"MSG_TRY_GET_AUDIOFOCUS: ");
                return diag_int(n, 0, 99999999) && self.audio_pass(l, 1, 12, b"") && self.se(1, 22, 0, 0, 0);
            }
            return false;
        }
        if let Some(b) = m.strip_prefix(b"GalConnectionSession : ") {
            for (p, e) in [(&b"guidanceStreamCallback = "[..], 1i32), (b"mediaStreamCallback = ", 2)] {
                if let Some(v) = b.strip_prefix(p) {
                    let Some(v) = btcm_bool(v) else { return false };
                    return self.audio_pass(l, 0, 0, b"") && self.se(8, e, v, 0, 0);
                }
            }
            for (p, e, slot) in [(&b"playbackStartCallback: "[..], 3i32, 13usize), (b"playbackStopCallback: ", 4, 14)] {
                if let Some(v) = b.strip_prefix(p) {
                    let Some(c) = clamp_byte(v) else { return false };
                    return self.audio_pass(l, 1, slot, b"") && self.se(8, e, c, 0, 0);
                }
            }
            let t: [(&[u8], i32, i32); 3] = [
                (b"AA First Music Play!", 5, 0),
                (b"==> onVoiceSessionNotification, VOICE_SESSION_START", 6, 1),
                (b"==> onVoiceSessionNotification, VOICE_SESSION_END", 6, 0),
            ];
            for (x, e, a) in t {
                if b == x {
                    return self.audio_pass(l, 0, 0, b"") && self.se(8, e, a, 0, 0);
                }
            }
            if b == b"Wireless connectivity is poor" {
                if !self.audio_pass(l, 2, 0, b"") {
                    self.poor_drop += 1;
                    return false;
                }
                self.se(8, 7, self.poor_drop, 0, 0);
                self.poor_drop = 0;
                return true;
            }
            return false;
        }
        if let Some(b) = m.strip_prefix(b"GalReceiverService : ") {
            if sw(b, b"onStartMusicCommand view = ") {
                return self.audio_pass(l, 1, 15, b"") && self.se(9, 1, 0, 0, 0);
            }
            if b == b"Current mode is not GPM mode, but the media status is playing, so send media pause to MD!" {
                return self.audio_pass(l, 1, 16, b"") && self.se(9, 2, 0, 0, 0);
            }
            if crate::is_one_of(b, &[b" sendBroadcast OEM_SOUND_ON", b"sendBroadcast OEM_SOUND_ON"]) {
                return self.audio_pass(l, 0, 0, b"") && self.se(9, 3, 1, 0, 0);
            }
            if crate::is_one_of(b, &[b" sendBroadcast OEM_SOUND_OFF", b"sendBroadcast OEM_SOUND_OFF"]) {
                return self.audio_pass(l, 0, 0, b"") && self.se(9, 3, 0, 0, 0);
            }
        }
        false
    }

    fn micom_audio_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        let (kind, rest) = if pm(m, b"startAudio() :  App Name : ", b" AudioType : ") {
            (1, chop(m, b"startAudio() :  App Name : "))
        } else if pm(m, b"endAudio() :  App Name : ", b" AudioType : ") {
            (0, chop(m, b"endAudio() :  App Name : "))
        } else {
            return self.micom_dipo_line(l);
        };
        let ctx = before_last(rest, b" AudioType : ");
        let n = after_last(rest, b" AudioType : ");
        if !diag_int(n, 0, 255) {
            return false;
        }
        let client = micom_client(ctx);
        self.audio_pass(l, 0, 0, b"") && self.se(10, 1, kind, num(n), client)
    }

    fn micom_dipo_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if has(m, b" AudioType : ") {
            return false;
        }
        const T: [(&[u8], i32, i32); 10] = [
            (b"startDiPOMusic() :  App Name : ", 14, 1),
            (b"endDiPOMusic() :  App Name : ", 14, 0),
            (b"startDiPOCall() :  App Name : ", 11, 1),
            (b"endDiPOCall() :  App Name : ", 11, 0),
            (b"startDiPOsiri() :  App Name : ", 12, 1),
            (b"endDiPOsiri() :  App Name : ", 12, 0),
            (b"startDiPORing() :  App Name : ", 16, 1),
            (b"endDiPORing() :  App Name : ", 16, 0),
            (b"startDiPOAlt() :  App Name :", 13, 1),
            (b"endDiPOAlt() :  App Name :", 13, 0),
        ];
        let Some((p, n, kind)) = T.iter().find(|(p, _, _)| sw(m, p)) else { return false };
        let client = micom_client(chop(m, p));
        self.audio_pass(l, 0, 0, b"") && self.se(10, 2, *kind, *n, client)
    }

    fn carplay_audio_line(&mut self, l: &Ln) -> bool {
        let Some(b) = l.msg.strip_prefix(b"[ DipoService ] ") else { return false };
        let b = chop(b, b" ");
        // (본문, audio_pass 방식, 칸, 값, d, e, a)
        type Row = (&'static [u8], u8, usize, &'static [u8], i32, i32, i32);
        const T: [Row; 31] = [
            (b"--< StartAudio : NaviSound - DIPOALT", 0, 0, b"", 11, 1, 1),
            (b"--< StartAudio : NaviSound - DIPOALT failed", 0, 0, b"", 11, 1, 1),
            (b"--< StartAudio : AltSound - DIPOALTSOUND", 0, 0, b"", 11, 2, 1),
            (b"--< StartAudio : AltSound - DIPOALTSOUND failed", 0, 0, b"", 11, 2, 1),
            (b"isDipoActivated : false", 1, 17, b"", 11, 3, 0),
            (b"onAudioStreamStart() MUSIC == phone bug fixed.", 1, 18, b"", 11, 4, 0),
            (b"onDuckAudio()", 0, 0, b"", 11, 6, 1),
            (b"onDisableBluetooth() ", 9, 0, b"", 15, 2, 0),
            (b"onSessionDetails() ", 9, 0, b"", 15, 3, 0),
            (b"sendBroadcast() ACTION_DISABLE_BLUETOOTH", 9, 0, b"", 15, 4, 0),
            (b"onUnDuckAudio", 0, 0, b"", 11, 6, 0),
            (b"onChangeMainAudioMode() MainAudio: DISABLE", 4, 22, b"0", 11, 7, 0),
            (b"onChangeMainAudioMode() MainAudio: ENABLE", 4, 22, b"1", 11, 7, 1),
            (b"onChangeMainAudioMode() MainAudio: SAME", 4, 22, b"2", 11, 7, 2),
            (b"requestAudioFocus() NOT CONTROLLER", 4, 23, b"0", 11, 8, 0),
            (b"requestAudioFocus() Music", 4, 23, b"1", 11, 8, 1),
            (b"requestAudioFocus() Phone", 4, 23, b"2", 11, 8, 2),
            (b"requestAudioFocus() Siri", 4, 23, b"3", 11, 8, 3),
            (b"onAudioStreamStart() MUSIC", 1, 28, b"", 11, 13, 0),
            (b"onAudioStreamStart() AudioType Media but not ready main audio", 1, 29, b"", 11, 14, 0),
            (b"=========> Don`t update Micom Update", 1, 30, b"", 11, 15, 0),
            (b"==) endDiPOMusic()", 1, 31, b"", 11, 16, 0),
            (b"ACTION_SHORTCUT_DIPO_CUSTOM ", 9, 0, b"", 11, 17, 0),
            (b"setOemNaviSound() true", 4, 33, b"1", 9, 5, 1),
            (b"setOemNaviSound() false", 4, 33, b"0", 9, 5, 0),
            (b"stopOemNaviGuide() ", 1, 34, b"", 9, 6, 0),
            (b"stopOemNaviGuide()", 1, 34, b"", 9, 6, 0),
            (b"onChangeNaviMode() TurnByTurn: ENABLE", 4, 35, b"1", 9, 7, 1),
            (b"onChangeNaviMode() TurnByTurn: DISABLE", 4, 35, b"0", 9, 7, 0),
            (b"", 0, 0, b"", 0, 0, 0),
            (b"", 0, 0, b"", 0, 0, 0),
        ];
        for (i, (t, mode, slot, v, d, e, a)) in T.iter().enumerate().take(29) {
            if b == *t {
                // DIPOALT failed 두 줄은 b=0이다.
                let bb = if i < 4 { i32::from(i % 2 == 0) } else { 0 };
                if *mode == 9 {
                    return self.se(*d, *e, *a, 0, 0);
                }
                return self.audio_pass(l, *mode, *slot, v) && self.se(*d, *e, *a, bb, 0);
            }
        }
        if let Some(v) = b.strip_prefix(b"Telematics Call is active : ") {
            let Some(v) = btcm_bool(v) else { return false };
            return self.audio_pass(l, 3, 19, &nb(v)) && self.se(11, 5, v, 0, 0);
        }
        if let Some(v) = b.strip_prefix(b"requestMusicStart() mIsMusicAudioFocusGained: ") {
            let Some(v) = btcm_bool(v) else { return false };
            return self.audio_pass(l, 4, 24, &nb(v)) && self.se(11, 9, v, 0, 0);
        }
        if let Some(v) = b.strip_prefix(b"==========================> updateMicomAudioStatus AudioType is ") {
            let n = match v {
                part if part == b"Unknown" => -1,
                part if part == b"Compatibility" => 0,
                part if part == b"Default" => 1,
                b"Media" => 2,
                part if part == b"Telephony" => 3,
                part if part == b"SpeechRecognition" => 4,
                b"Alert" => 5,
                _ => return false,
            };
            return self.audio_pass(l, 4, 25, &nb(n)) && self.se(11, 10, n, 0, 0);
        }
        if let Some(n) = b.strip_prefix(b"getModeManager().getCurrentMode():") {
            return diag_int(n, -1, 65535) && self.audio_pass(l, 4, 26, n) && self.se(11, 11, num(n), 0, 0);
        }
        if let Some(v) = b.strip_prefix(b"mIsMusicAudioFocusGained:") {
            let Some(v) = btcm_bool(v) else { return false };
            return self.audio_pass(l, 4, 27, &nb(v)) && self.se(11, 12, v, 0, 0);
        }
        if gm(b, b"onChangeNaviRoute() status:[0-9]") {
            let n = chop(b, b"onChangeNaviRoute() status:");
            return self.audio_pass(l, 4, 32, n) && self.se(9, 4, num(n), 0, 0);
        }
        false
    }

    fn gal_run_pass(&mut self, l: &Ln, ev: usize, v: &[u8]) -> bool {
        let s = clock_secs(l.clock);
        let ev = ev.min(2);
        if self.gal_run_val[ev] != v {
            self.gal_run_val[ev] = v.to_vec();
            self.gal_run_n[ev] = 0;
        }
        self.gal_run_n[ev] += 1;
        if self.gal_run_n[ev] <= 3 {
            self.gal_run_at[ev] = s;
            return true;
        }
        if s >= self.gal_run_at[ev] && s - self.gal_run_at[ev] < 60 {
            return self.audio_drop_now();
        }
        self.gal_run_at[ev] = s;
        true
    }

    fn gal_native_line(&mut self, l: &Ln) -> bool {
        let m = l.msg;
        if l.level == b"W" {
            if let Some(a) = m.strip_prefix(b"Sending unexpected message on channel ") {
                if !ranged(a, 0, 255) {
                    return false;
                }
                if !self.audio_pass(l, 4, 20, a) || !self.gal_run_pass(l, 1, a) {
                    self.gal_drop_channel += 1;
                    return false;
                }
                self.se(16, 1, num(a), 0, self.gal_drop_channel);
                self.gal_drop_channel = 0;
                return true;
            }
        }
        if l.level == b"E" && pm(m, b"Failed to dispatch message of type ", b" size=") {
            let r = chop(m, b"Failed to dispatch message of type ");
            let (a, b) = (before(r, b" size="), after(r, b" size="));
            if !ranged(a, 0, 65535) || !digits(b) || (b.len() > 1 && b.first() == Some(&b'0')) {
                return false;
            }
            let c = if b.len() > 5 || num(b) > 65535 { 65535 } else { num(b) };
            if !self.audio_pass(l, 4, 21, a) || !self.gal_run_pass(l, 2, a) {
                self.gal_drop_type += 1;
                return false;
            }
            self.se(16, 2, num(a), c, self.gal_drop_type);
            self.gal_drop_type = 0;
            return true;
        }
        false
    }

}

impl BasicFilter {
    /// `append_long_stream`. 실패하면 false(셸 `failed`).
    fn append_stream(&mut self, l: &Ln, saved: &[u8], nav: bool, companion: bool) -> bool {
        if let Some(rows) = &mut self.memory {
            if nav { rows.nav.append(saved); } else { rows.events.append(saved); }
            return true;
        }
        let (stem, base, count, line_cap, byte_cap) = if nav { ("navlog.txt", 0usize, 8usize, NAV_LINE_CAP, NAV_BYTE_CAP) } else { ("events.txt", 8, 4, EVENT_LINE_CAP, EVENT_BYTE_CAP) };
        let size = saved.len() as i32 + 1;
        if size > byte_cap {
            return false;
        }
        let name = |i: usize| if i == 0 { stem.to_string() } else { format!("{stem}.{i}") };
        for i in 0..count {
            let d = self.p(&name(i));
            if is_link(&d) || (super::shared::exists(&d) && !is_file(&d)) {
                return false;
            }
        }
        if self.stream_lines[base] >= line_cap || self.stream_bytes[base] + size > byte_cap {
            let idx = base + count - 1;
            if nav {
                self.nav_drop += self.stream_lines[idx];
                self.nav_drop_bytes += self.stream_bytes[idx];
                self.nav_rotations += 1;
            } else {
                self.event_drop += self.stream_lines[idx];
                self.event_drop_bytes += self.stream_bytes[idx];
                self.event_rotations += 1;
            }
            let last = self.p(&name(count - 1));
            if super::shared::exists(&last) && std::fs::remove_file(&last).is_err() {
                return false;
            }
            let mut i = count - 1;
            while i > 0 {
                let j = i - 1;
                let src = self.p(&name(j));
                if super::shared::exists(&src) && std::fs::rename(&src, self.p(&name(i))).is_err() {
                    return false;
                }
                i = j;
            }
            if !write_file(&self.p(stem), b"", false) {
                return false;
            }
            // Move metadata with the files only after all renames succeeded.
            // The two disjoint rings have eight navigation and four event slots.
            fn rotate<T>(slots: &mut [T; 12], nav: bool) {
                if nav { slots[..8].rotate_right(1) } else { slots[8..].rotate_right(1) }
            }
            rotate(&mut self.stream_lines, nav);
            rotate(&mut self.stream_bytes, nav);
            rotate(&mut self.stream_first, nav);
            rotate(&mut self.stream_last, nav);
            self.stream_lines[base] = 0;
            self.stream_bytes[base] = 0;
            self.stream_first[base] = none();
            self.stream_last[base] = none();
        }
        if !super::shared::append_line(&self.p(stem), saved) {
            return false;
        }
        let at = l.stamp;
        if self.stream_lines[base] == 0 {
            at.clone_into(&mut self.stream_first[base]);
        }
        at.clone_into(&mut self.stream_last[base]);
        self.stream_lines[base] += 1;
        self.stream_bytes[base] += size;
        if nav {
            self.nav_accepted += 1;
            self.nav_bytes += size;
            return true;
        }
        self.event_accepted += 1;
        self.event_bytes += size;
        let head = self.p("events-first.txt");
        if companion {
            if !self.head_taken {
                return true;
            }
            self.head_taken = false;
            if !is_file(&head) || is_link(&head) || !super::shared::append_line(&head, saved) {
                return false;
            }
            at.clone_into(&mut self.head_last);
            self.head_lines += 1;
            self.head_bytes += size;
            if self.head_lines >= 256 || self.head_bytes >= 524288 {
                self.head_closed = 1;
            }
            return true;
        }
        self.head_taken = false;
        let (mut need, mut rows) = (size, 1);
        if !self.extra.is_empty() {
            rows = 2;
            need = size + (l.date.len() + l.clock.len() + l.pid.len() + l.tid.len() + l.level.len() + l.tag.len() + self.extra.len()) as i32 + 8;
        }
        if self.head_closed == 0 {
            if self.head_lines >= 256 || self.head_bytes + size > 524288 {
                self.head_closed = 1;
            } else if self.head_lines + rows > 256 || self.head_bytes + need > 524288 {
            } else if self.head_sig_take() {
                if !is_file(&head) || is_link(&head) || !super::shared::append_line(&head, saved) {
                    return false;
                }
                if self.head_lines == 0 {
                    at.clone_into(&mut self.head_first);
                }
                at.clone_into(&mut self.head_last);
                self.head_lines += 1;
                self.head_bytes += size;
                if rows != 1 {
                    self.head_taken = true;
                }
                if rows == 1 && (self.head_lines >= 256 || self.head_bytes >= 524288) {
                    self.head_closed = 1;
                }
            }
        }
        true
    }

    #[inline(never)]
    fn stream_kind_nav(&self, l: &Ln) -> bool {
        let o = self.out.as_slice();
        let mut nav = false;
        if l.tag == b"DanpungLane" {
            nav = !(has(o, b"diagnostic failure") || has(o, b" session ") || sw(o, b"session "));
        } else if l.tag == b"DanpungCpLanes" {
            let ev = sw(o, b"cp_capability ")
                || sw(o, b"themegate ")
                || [&b" stage=1 "[..], b" stage=3 ", b" stage=8 ", b" stage=9 ", b" stage=10 ", b" stage=12 ", b" stage=13 ", b" stage=15 "]
                    .iter()
                    .any(|s| pm(o, b"cpdiag ", s))
                || has(o, b"diagnostic failure");
            nav = !ev;
        }
        if [
            &b"aacompact v=1 "[..],
            b"src=aa navproto ",
            b"src=aa aaversion ",
            b"src=aa aaraw ",
            b"src=aa aakind ",
            b"src=aa aasink ",
            b"src=aa aaav ",
            b"src=aa aabuf ",
            b"src=aa aapark ",
            b"src=aa aagal ",
            b"src=aa aasdp ",
            b"src=aa navinit ",
            b"src=aa navstart ",
            b"src=aa aaaudio ",
            b"src=aa aaplay ",
            b"labkey v=2 ",
        ]
        .iter()
        .any(|p| sw(o, p))
        {
            nav = false;
        }
        nav
    }

    fn crash_sync(&mut self) {
        let Some(raw) = uptime_raw() else { return };
        let up = num(before(&raw, b"."));
        if up - self.sync_at < 5 {
            return;
        }
        self.sync_at = up;
        self.crash_syncs += 1;
        crate::sys::process::sync_files();
    }

    fn failed(&mut self) -> i32 {
        self.stats();
        74
    }

    /// 분류기 분기(`case "$_classifier"`). 셸 종료 상태를 돌려준다.
    fn classify(&mut self, l: &mut Ln) -> bool {
        let m = l.msg;
        if let Some(row) = super::shared::numeric_diagnostic(l.tag, m) {
            self.out = row;
            return true;
        }
        if has(m, b"danpung-cpc-admit ") || super::records::lossless_probe_candidate(l.tag, m) {
            return false;
        }
        if has(m, b"cpuisync") || has(m, b"aacompact") || has(m, b"danpung-info-appear") || has(m, b"danpung-appearance") {
            return match display_diag(l.tag, l.level, l.msg) {
                Some(d) => {
                    self.out = d;
                    true
                }
                None => false,
            };
        }
        let lv = l.level;
        let any = |set: &[u8]| lv.len() == 1 && set.contains(&lv[0]);
        match l.tag {
            part if part == b"AndroidRuntime" && any(b"EF") => self.java_line(l),
            b"libc" if lv == b"F" => self.libc_line(l),
            b"DEBUG" if any(b"IWEF") => self.debug_line(l),
            part if part == b"dalvikvm" && any(b"WEF") => self.dalvik_line(l),
            part if part == b"ActivityManager" && any(b"IWEF") => {
                self.pp_proc_note(l);
                self.activity_line(l) || self.activity_start_line(l)
            }
            part if part == b"AAProjection" && any(b"VDIWEF") => {
                self.aa_audio_line(l) || self.aa_pp_line(l) || self.aa_gpm_line(l) || self.aa_system_line(l) || self.aa_link_line(l) || self.aa_session_line(l)
            }
            part if part == b"CarPlayService" && any(b"VDIWEF") => self.cp_system_line(l) || self.cp_native_line(l),
            part if part == b"MountService" && any(b"DIWE") => self.mount_system_line(l),
            part if part == b"A2dpStateMachine" && any(b"DIWE") => self.bt_system_line(l),
            part if part == b"MediaFocusControl" && any(b"IWE") => self.focus_system_line(l),
            part if part == b"BTCMService" && lv == b"I" => self.btcm_system_line(l),
            part if part == b"BTCMStateMachine" && lv == b"I" => self.btcm_sm_line(l),
            part if part == b"DanpungMedia" && lv == b"I" => {
                if sw(m, b"media v=3 ") {
                    if !super::records::media_v3_bytes(m) {
                        false
                    } else {
                        if has(m, b" changed=0 ") || ew(m, b" changed=0") {
                            let min = l.stamp.get(..11).unwrap_or_default();
                            if self.media_v3_min != min {
                                self.media_v3_min = min.to_vec();
                                self.media_v3_unchanged = 0;
                            }
                            if self.media_v3_unchanged >= 6 {
                                self.media_drop = true;
                                return false;
                            }
                            self.media_v3_unchanged += 1;
                        }
                        m.clone_into(&mut self.out);
                        true
                    }
                } else if super::records::media_v2_bytes(m) {
                    m.clone_into(&mut self.out);
                    true
                } else {
                    false
                }
            }
            part if crate::is_one_of(part, &[b"DanpungClimate", b"DanpungTheme", b"DanpungExistingAp"]) && any(b"VDIWEF") => {
                match super::records::structured_tag_line(l.tag, m) {
                    Some(row) => {
                        row.clone_into(&mut self.out);
                        true
                    }
                    None => false,
                }
            }
            part if part == b"DanpungPPSwitch" && any(b"VDIWEF") => self.switch_line(l),
            part if part == b"DanpungBt" && lv == b"I" => match bt_guard_event(l.msg) {
                Some(e) => {
                    fill_parts(&mut self.out, &[b"btguard v=1 ev=", &nb(e)]);
                    true
                }
                None => false,
            },
            part if part == b"DanpungPPOwner" && any(b"VDIWEF") => {
                self.owner_line(l)
                    || self.owner_auto_line(l)
                    || self.owner_keepbt_line(l)
                    || self.owner_fallback_line(l)
                    || self.owner_family(l)
                    || self.owner_cplayout_line(l)
            }
            part if part == b"PhoneProjection" && any(b"DIWE") => self.pp_system_line(l),
            part if part == b"DiPOManager" && lv == b"E" => self.dipo_system_line(l),
            part if part == b"DanpungPattern" && lv == b"I" => self.pattern_line(l),
            part if part == b"MicomAudioManager" && any(b"DIWEF") => self.micom_audio_line(l),
            part if part == b"CarPlay_" && any(b"IWEF") => self.carplay_audio_line(l) || self.cp_active_line(l) || self.cp_boot_line(l),
            part if part == b"TccCarPlay" && any(b"IWEF") => {
                if has(l.msg, b"danpung-cp-link ") {
                    match cp_link_message(l.msg) {
                        Some(v) => {
                            fill_parts(&mut self.out, &[b"danpung-cp-link ", &v]);
                            self.cpl_msg = v;
                            true
                        }
                        None => false,
                    }
                } else {
                    self.cp_active_line(l) || self.cp_boot_line(l)
                }
            }
            part if part == b"hostapd" && any(b"IWE") => self.cp_active_line(l) || self.cp_boot_line(l),
            part if part == b"dnsmasq" && lv == b"I" => self.cp_active_line(l) || self.cp_boot_line(l),
            part if crate::is_one_of(part, &[b"DanpungLane", b"DanpungCpLanes"]) && any(b"VDIWEF") => self.own_line(l),
            part if part == b"GalReceiver" && any(b"WE") => self.gal_native_line(l),
            b"iAP2" if lv == b"D" => self.cp_boot_line(l),
            b"iAP2" if lv == b"E" => self.iap2_native_line(l) || self.iap2_shape(l),
            _ => false,
        }
    }

    fn feed(&mut self, raw: &[u8], ring: Option<usize>) -> Result<FeedStatus, i32> {
        self.input += 1;
        if self.memory.is_none() && self.input & 255 == 0 {
            self.stats();
            self.live_write(true, true);
        }
        let line = match raw.strip_suffix(b"\r") {
            Some(body) if has(body, b" iAP2:") || has(body, b" iAP2 ") => body,
            _ => raw,
        };
        let reject = |f: &mut Self, tag: &[u8]| {
            f.rejected += 1;
            f.reject(tag);
            Ok(FeedStatus::Continue)
        };
        if line.len() > 2048 {
            self.oversize += 1;
            return reject(self, b"");
        }
        if line.iter().any(|&c| matches!(c, 1..=8 | 11..=31 | 127)) {
            return reject(self, b"");
        }
        let Some(separator) = super::shared::find(line, b": ") else {
            return reject(self, b"");
        };
        let (prefix, rest) = line.split_at(separator);
        let Some([date, clock, pid, tid, level, tag]) = super::shared::exact_words(prefix) else {
            return reject(self, b"");
        };
        if !day_shape(date) || !clock_ms_shape(clock) || !number(pid) || !number(tid) {
            return reject(self, tag);
        }
        // The timestamp normalizes internal whitespace. Shape checks above
        // guarantee exactly 5 + 1 + 12 bytes for every accepted row.
        let mut stamp = *b"00-00 00:00:00.000";
        stamp[..5].copy_from_slice(date);
        stamp[6..].copy_from_slice(clock);
        let msg = trim_start(rest.get(2..).unwrap_or_default());
        let mut l = Ln { date, clock, pid, tid, level, tag, msg, stamp: &stamp };
        let mut skip_equal = false;
        self.live_row = true;
        if let Some(r) = ring {
            let inclusive = self.g.s_left <= 0;
            let (admission, live) = self.g.direct(line, l.stamp, r, self.replay.as_mut().map(|g| &mut g[r]), inclusive);
            self.live_row = live;
            match admission {
                0 => {}
                3 => skip_equal = true,
                2 => return Ok(FeedStatus::Reattach(String::from_utf8_lossy(l.date).into_owned())),
                _ => {
                    self.skipped += 1;
                    return Ok(FeedStatus::Continue);
                }
            }
        } else if !self.g.token.is_empty() {
            match self.g.epoch_ring(line, l.stamp, ring) {
                0 => {}
                2 => {
                    self.reattach = true;
                    l.date.clone_into(&mut self.reattach_day);
                    return Ok(FeedStatus::Reattach(String::from_utf8_lossy(l.date).into_owned()));
                }
                _ => {
                    self.skipped += 1;
                    return Ok(FeedStatus::Continue);
                }
            }
            self.g.s_active = 0;
        } else {
            if l.tag == b"DanpungLogEpoch" {
                return Ok(FeedStatus::Continue);
            }
            if !self.g.s_floor_day.is_empty() {
                let inc = self.g.s_left <= 0;
                match self.g.skip_live(l.stamp, l.date, inc) {
                    0 | 3 => {}
                    2 => {
                        self.reattach = true;
                        l.date.clone_into(&mut self.reattach_day);
                        return Ok(FeedStatus::Reattach(String::from_utf8_lossy(l.date).into_owned()));
                    }
                    _ => {
                        self.skipped += 1;
                        return Ok(FeedStatus::Continue);
                    }
                }
            }
        }
        self.out.clear();
        self.masked = false;
        self.audio_drop = false;
        self.hud_drop = false;
        self.media_drop = false;
        self.extra.clear();
        self.nav.emit = false;
        let tm = cat(&[l.tag, b":", l.msg]);
        // `case "$TAG:$MSG"`: 태그에 `:`가 있어도 셸과 같게 이어 붙인 문자열로 본다.
        let in_tm = |t: &[u8], k: &[u8]| sw(&tm, t) && has(tm.get(t.len()..).unwrap_or_default(), k);
        let navable = in_tm(b"CarPlayService:", b"onSession")
            || in_tm(b"CarPlayService:", b"onAudioStream")
            || in_tm(b"CarPlay_:", b"DIPOALT")
            || [&b"Alt:"[..], b"Alt audio setting up ", b"ThreadPlayback()", b"danpung-nav-audio v=1 ", b"danpung-nav-audio v=2 ", b"danpung-nav-audio v=3 ", b"danpung-nav-audio v=4 "]
                .iter()
                .any(|k| in_tm(b"TccCarPlay:", k));
        if self.live_row && navable && self.nav.event(l.tag, l.msg, l.stamp, &cat(&[l.pid, b"/", l.tid])) {
            self.live_dirty = true;
        }
        // The in-memory incident replay also needs original PID/TID and
        // logger time. This monitor has no sockets, device probes or writes.
        if self.memory.is_some() || (self.live_row && !skip_equal && self.g.s_active != 1) {
            self.aa_timing.observe(&l);
        }
        let mut ok = self.classify(&mut l);
        // Only correlate admitted live rows. A replayed log must never sample current sockets.
        if self.live_row && !skip_equal && self.g.s_active != 1 {
            if let Some(row) = self.aa_tcp.observe(&l, self.memory.is_none()).or_else(|| aa_video::observe(&l)).or_else(|| self.projection_net.observe(&l, ok)) {
                if ok {
                    self.extra = row; // preserve existing systemevent and live.kv semantics
                } else {
                    self.out = row;
                    ok = true;
                }
            }
        }
        if self.nav.emit {
            if !self.out.is_empty() && ok {
                self.extra = cat(&[b"navaudio v=1 ", &self.nav.summary]);
            } else {
                fill_parts(&mut self.out, &[b"navaudio v=1 ", &self.nav.summary]);
                ok = true;
            }
        }
        if !ok || self.out.is_empty() {
            if self.audio_drop || self.hud_drop || self.media_drop {
                return Ok(FeedStatus::Continue);
            }
            return reject(self, l.tag);
        }
        let mut saved = std::mem::take(&mut self.line_buf);
        l.render(&mut saved, &self.out);
        if saved.len() > 2048 {
            self.oversize += 1;
            return reject(self, l.tag);
        }
        if l.stamp == self.last_stamp {
            self.last_lines += 1;
        } else {
            l.stamp.clone_into(&mut self.last_stamp);
            self.last_lines = 1;
        }
        if skip_equal || (ring.is_none() && self.g.s_active == 1) {
            if self.g.s_left > 0 {
                self.g.s_left -= 1;
                self.skipped += 1;
                return Ok(FeedStatus::Continue);
            }
            self.g.s_active = 0;
        }
        if self.live_row {
            let o = self.out.as_slice();
            if gm(o, b"danpung-cp-link v=[12] *") {
                self.cpl_native.clone_from(&self.cpl_msg);
                self.live_dirty = true;
            } else if sw(o, b"systemevent v=1 domain=2 event=4 ") {
                self.cp_link_begin(&l);
            } else if sw(o, b"systemevent v=1 domain=2 event=5 ") || sw(o, b"systemevent v=1 domain=2 event=3 ") {
                self.cpl_active = 0;
                self.live_dirty = true;
            } else if (sw(o, b"systemevent v=1 domain=2 event=14 ") || sw(o, b"systemevent v=1 domain=2 event=15 ")) && self.cp_link_observe(&l) {
                self.extra.clone_from(&self.cpl_line);
            }
        }
        if self.masked {
            self.redacted += 1;
        }
        self.accepted += 1;
        let nav = self.stream_kind_nav(&l);
        if !self.append_stream(&l, &saved, nav, false) {
            return Err(self.failed());
        }
        if super::mirrored_diagnostic(&self.out) && !self.append_stream(&l, &saved, !nav, false) {
            return Err(self.failed());
        }
        if !self.extra.is_empty() {
            l.render(&mut saved, &self.extra);
            self.accepted += 1;
            if !self.append_stream(&l, &saved, false, true) {
                return Err(self.failed());
            }
        }
        self.line_buf = saved;
        self.head_taken = false;
        if self.memory.is_some() { return Ok(FeedStatus::Continue); }
        if self.live_row {
            self.live_note(&l);
            self.live_write(false, true);
        }
        if sw(&self.out, b"systemevent v=1 ") {
            self.system_accepted += 1;
            if self.live_row { self.audio_note(); }
        }
        if self.live_row && crate::is_one_of(l.tag, &[b"AndroidRuntime", b"libc", b"DEBUG"]) {
            self.crash_sync();
        }
        Ok(FeedStatus::Continue)
    }

    /// M8 직접 리더용: 두 링에 각각 쓴 `DanpungLogEpoch` 토큰을 따로 추적한다(T2 결합 지점).
    #[allow(dead_code)]
    pub fn set_dual_epoch(&mut self, main_tok: &[u8], sys_tok: &[u8]) {
        self.g.token = main_tok.to_vec();
        self.g.second = sys_tok.to_vec();
        self.g.left = 2;
    }

    pub(crate) fn resume_ring_input(&mut self, skip: &[u8], seen: [bool; 2]) {
        self.g.inherit(seen);
        self.g.s_left = num(after_last(skip, b"|"));
        self.replay = Gate::replay(skip);
    }

    pub(crate) fn admitted(&self) -> [bool; 2] { self.g.admitted() }

    /// 링을 아는 공급자(M8)의 한 줄. 각 링은 자기 마커 뒤부터 통과한다.
    #[allow(dead_code)]
    pub fn feed_ring_line(&mut self, ring_is_system: bool, line: &[u8]) -> Result<FeedStatus, i32> {
        self.fresh_tbt = false;
        self.feed(line, Some(usize::from(ring_is_system)))
    }

    /// Only the current, admitted, range-checked TBTOUT record. Never replay live.kv.
    #[cfg(target_os = "linux")]
    pub(crate) fn current_tbt(&self) -> Option<&[u8]> {
        self.fresh_tbt.then_some(&self.live_tbt)
    }

    /// 주기 작업(셸에는 없다. 입력이 없을 때 `live.kv`를 최신으로 둔다).
    #[allow(dead_code)]
    pub fn tick_periodic(&mut self) {
        self.live_write(false, true);
    }
}

impl Filter for BasicFilter {
    fn feed_line(&mut self, line: &[u8]) -> Result<FeedStatus, i32> {
        self.feed(line, None)
    }

    fn finish(mut self, signal: Option<i32>) -> i32 {
        if let Some(sig) = signal {
            self.live_write(true, false);
            self.stats();
            return if sig == 2 { 130 } else { 143 };
        }
        self.live_write(true, false);
        if !self.stats() {
            return self.failed();
        }
        let done = self.p("filter.done");
        if super::shared::exists(&done) || is_link(&done) {
            return self.failed();
        }
        if !write_atomic(&self.p("filter.done.tmp"), &done, b"ok") {
            return self.failed();
        }
        if self.reattach {
            request_reattach("reattach.request", &self.reattach_day);
            return 76;
        }
        0
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn only_numeric_ev_stop_band_survives() {
        let row = "v=1 seq=42 kind=32774 bytes=40 scan=1 parse=2 level=-1 fields=2 steps=0 lanes=- dirs=0 shapes=0 recfields=0 unknown=0 overflow=0 tagcap=0 tags=- psteps=0 planes=- pdirs=0 prec=0 selected=-1 frame=0 gate=0 output=0";
        assert!(super::nav_diag_ok(row.as_bytes()));
        for band in ["0", "1", "2", "3", "180000", "2 name=private", "2 evnext=0", "-1"] {
            assert_eq!(super::nav_diag_ok(format!("{row} evnext={band}").as_bytes()), matches!(band, "0" | "1" | "2"));
        }
    }

    use super::*;

    #[test]
    fn projected_tokens_use_only_the_current_record_and_keep_the_same_redactions() {
        let dir = std::env::temp_dir().join(format!("dp-own-record-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut filter = BasicFilter::open(&dir, &Start::default()).unwrap();
        for (input, expected, masked) in [
            ("turn ignored=raw tick stray", "turn tick", false),
            ("t=1780000000123 up=123456789 src=aa", "t=1780000000123 up=123456789 src=aa", false),
            ("lane_m=15epoch=7 age=123456789 src=cp", "lane_m=15 epoch=7 age=######### src=cp", true),
            ("lane_m=bad=0epoch=8", "lane_m=<value-redacted> epoch=8", true),
            ("lane_m=15epoch=04", "lane_m=15 epoch=<value-redacted>", true),
            ("lane_m=epoch=", "lane_m=<value-redacted> epoch=<value-redacted>", true),
            ("src=bad t=01 pub=-", "src=<value-redacted> t=<value-redacted> pub=-", true),
            ("ep=5/7 caller=private tail=discard", "ep=5/7 caller=<symbol-redacted>", false),
            ("src=cp private note=discard ar=garbage", "src=cp ar=<value-redacted>", true),
            ("unknown=private free-text", "", false),
            ("turn", "turn", false),
        ] {
            filter.masked = false;
            assert_eq!(filter.own_tokens(input.as_bytes()), !expected.is_empty());
            assert_eq!(filter.out, expected.as_bytes());
            assert_eq!(filter.masked, masked);
        }
        drop(filter);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn only_the_registered_source_and_path_can_emit_hud_or_bar_rows() {
        let dir = std::env::temp_dir().join(format!("dp-hud-rows-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut filter = BasicFilter::open(&dir, &Start::default()).unwrap();
        for source in ["aa", "cp", "stocknavi", "unknown"] {
            for path in 0..=8 {
                let phone = matches!((source, path), ("aa", 1) | ("cp", 2));
                let turn = format!("x src={source} hudturn v=1 seq=1 path={path} len=0 b0=-1 b1=-1 b2=-1 b3=-1 b4=-1 proj=1 skip=0");
                let accept = phone || (source == "stocknavi" && matches!(path, 3 | 8));
                let row = filter.projection_text(b"DanpungLane", turn.as_bytes());
                assert_eq!(row.is_some(), accept);
                if let Some(text) = row {
                    assert_eq!(text, turn.trim_start_matches("x ").as_bytes());
                }
                for ev in 0..=19 {
                    let msg = format!("x src={source} trapbar v=1 seq=1 ev={ev} path={path} bar=0 stock=0 zone=1");
                    let got = filter.projection_text(b"DanpungLane", msg.as_bytes());
                    let pass = (phone && matches!(ev, 10..=12 | 14..=17))
                        || (source == "stocknavi" && path <= 2 && matches!(ev, 1..=9 | 13));
                    assert_eq!(got.is_some(), pass, "{msg}");
                    if let Some(text) = got {
                        assert_eq!(text, msg.trim_start_matches("x ").as_bytes());
                    }
                }
            }
        }
        drop(filter);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn device_chooser_and_disconnect_are_distinct_and_numeric() {
        use crate::logd::{BasicFilter, Filter, Start};
        let dir = std::env::temp_dir().join(format!("dcore-popup-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut filter = BasicFilter::open(&dir, &Start::default()).unwrap();
        for row in [
            "D AAProjection: GalReceiverService : onAllKeyForService action = 1, flags = 0, keyCode = 279, isViewHandled = false",
            "I PhoneProjection: [ WirelessPhoneProjectionReceiver ] WirelessPhoneProjectionReceiver Action is: com.daudio.app.PhoneProjection.Wireless.GLOBAL_POPUP",
            "D PhoneProjection: [ f ] isAllDeviceSettingsOff: true",
            "I PhoneProjection: [ WirelessAlertDialogActivity ] <======= showAlertDialog Start =======> isPopupType = 8",
            "D AAProjection: GalReceiverService : onAllKeyForService action = 1, flags = 0, keyCode = 294, isViewHandled = false",
            "D AAProjection: GalReceiverService : onAllKeyForService action = 1, flags = 0, keyCode = 91, isViewHandled = false",
            "I PhoneProjection: [ PhoneProjectionReceiver ] =====>> ACTION_SHOW_COMMON_POPUP, popup type is  <<=====4",
            "I DanpungLane: dp src=aa aaav v=1 link=1 high=1 ch=20 sync=1 limit=300 vtc=1 min=40 max=70 on=1 gate=0 start=2 opt=6 bad=0 audio=150 video=85 pair=64 paced=22 miss=0 skew=-23 lag=66 wait=0 focus=1 hints=3 clock=1",
            "I DanpungLane: dp src=aa aapark v=1 link=9 moving=0 p=1 brake=-1 epb=0 reg=0",
            "I DanpungLane: dp src=aa aapark v=1 link=9 moving=2 p=1 brake=-1 epb=0 reg=0",
            "I DanpungLane: dp src=aa aapark v=1 link=9 moving=0 p=1 brake=-1 epb=0 reg=0 private",
            "I DanpungLane: dp src=aa aaav v=2 link=1 high=1 ch=20 sync=1 limit=300 vtc=1 min=40 max=70 on=1 gate=0 start=2 opt=6 bad=0 audio=150 video=85 pair=64 paced=22 miss=0 skew=-23 lag=66 wait=0 focus=1 hints=3 clock=1 elapsed=17 done=17 abort=2 samples=60 pre=420 post=122 late=1 bound=3",
            "I DanpungLane: dp src=aa aabuf v=1 link=7 lead_ms=80 primed=2 warm=101 fail=0 queued=214 over=141 badlag=0 reset=2 gap=1 skew=-622 holds=338 done=337 abort=1 ahead=639 spent=5555 peak=430",
            "I DanpungLane: dp src=aa aabuf v=1 link=7 lead_ms=80 primed=2 warm=101 fail=0 queued=214 over=141 badlag=0 reset=2 gap=1 skew=-622 holds=338 done=337 abort=1 ahead=639 spent=5555 peak=432 private",
            "I DanpungLane: dp src=aa aabuf v=1 link=7 lead_ms=80 primed=2 warm=101 fail=0 queued=214 over=141 badlag=0 reset=2 gap=1 skew=-622 holds=338 done=337 abort=1 ahead=1639 spent=5555 peak=430",
            "I DanpungLane: dp src=aa aaav v=2 link=1 high=1 ch=20 sync=1 limit=300 vtc=1 min=40 max=70 on=1 gate=0 start=2 opt=6 bad=0 audio=150 video=85 pair=64 paced=22 miss=0 skew=-23 lag=66 wait=0 focus=1 hints=3 clock=1 elapsed=17 done=17 abort=2 samples=60 pre=420 post=122 late=1 bound=3 private",
            "I DanpungLane: dp src=aa aaav v=2 link=1 high=1 ch=20 sync=1 limit=300 vtc=1 min=40 max=70 on=1 gate=0 start=2 opt=6 bad=0 audio=150 video=85 pair=64 paced=22 miss=0 skew=-23 lag=66 wait=0 focus=1 hints=3 clock=1 elapsed=501 done=17 abort=2 samples=60 pre=420 post=122 late=1 bound=3",
            "I DanpungLane: dp src=aa aaav v=1 link=1 high=1 ch=20 sync=1 limit=300 vtc=1 min=40 max=70 on=1 gate=0 start=2 opt=6 bad=0 audio=150 video=85 pair=64 paced=22 miss=0 skew=-23 lag=66 wait=0 focus=1 hints=3 clock=1 private",
            "I DanpungLane: dp src=aa aasink v=1 ev=2 kind=32789 ok=45 fail=0",
            "I DanpungLane: dp src=aa aagal v=1 link=1 offer=3 sub=3 tx=2 soc=75500 range=321000 cap=77400 wh=58437 forecasts=1 invalid=0 q=2 m=120 left=88 eta=23 pct=0 dte=45 sec=-1 min=70 watt=50 dwell=-1 stops=1 charge=1 routes=1 bad=0 legs=2 steps=3 dest=1 nack=1 retry=2 radv=1 ropen=1 rrx=4 rdo=3 rok=2 rbad=1",
            "I DanpungLane: dp src=aa aagal v=2 link=1 offer=3 sub=0 tx=1 soc=75500 range=321000 cap=77400 wh=58437 forecasts=1 invalid=0 q=2 m=120 left=88 eta=23 pct=0 dte=45 sec=-1 min=70 watt=50 dwell=-1 stops=1 charge=1 routes=1 bad=0 legs=2 steps=3 dest=1 nack=1 retry=2 radv=1 ropen=1 rrx=4 rdo=3 rok=2 rbad=1 seed=3 seen=1 txsoc=54000",
            "I DanpungLane: dp src=aa aagal v=2 link=1 offer=3 sub=0 tx=1 soc=75500 range=321000 cap=77400 wh=58437 forecasts=1 invalid=0 q=2 m=120 left=88 eta=23 pct=0 dte=45 sec=-1 min=70 watt=50 dwell=-1 stops=1 charge=1 routes=1 bad=0 legs=2 steps=3 dest=1 nack=1 retry=2 radv=1 ropen=1 rrx=4 rdo=3 rok=2 rbad=1 seed=4 seen=1 txsoc=54000",
            "I DanpungLane: dp src=aa aagal v=2 link=1 offer=3 sub=0 tx=1 soc=75500 range=321000 cap=77400 wh=58437 forecasts=1 invalid=0 q=2 m=120 left=88 eta=23 pct=0 dte=45 sec=-1 min=70 watt=50 dwell=-1 stops=1 charge=1 routes=1 bad=0 legs=2 steps=3 dest=1 nack=1 retry=2 radv=1 ropen=1 rrx=4 rdo=3 rok=2 rbad=1 seed=3 seen=1 txsoc=99999 private",
            "I DanpungLane: dp src=aa aagal v=1 link=1 offer=3 sub=3 tx=2 soc=75500 range=321000 cap=77400 wh=58437 forecasts=1 invalid=0 q=3 m=120 left=88 eta=23 pct=0 dte=45 sec=-1 min=70 watt=50 dwell=-1 stops=1 charge=1 routes=1 bad=0 legs=2 steps=3 dest=1 nack=1 retry=2 radv=1 ropen=1 rrx=4 rdo=3 rok=2 rbad=1 private",
            "I DanpungLane: dp src=aa aasink v=1 ev=2 kind=32789 ok=15 fail=0 private",
        ] {
            filter.feed_line(format!("12-20 21:57:24.420 1042 101 {row}").as_bytes()).unwrap();
        }
        assert_eq!(filter.finish(None), 0);
        let s = std::fs::read_to_string(dir.join("events.txt")).unwrap();
        for needle in ["event=46 a=279", "event=46 a=294", "event=44 a=1", "event=45 a=1",
                       "event=34 a=8", "event=44 a=2 b=4", "skew=-23 lag=66 wait=0 focus=1 hints=3 clock=1", "pre=420 post=122 late=1 bound=3", "legs=2 steps=3 dest=1", "aasink v=1 ev=2 kind=32789 ok=45 fail=0"] {
            assert!(s.contains(needle), "{needle} in {s}");
        }
        assert!(s.contains("aapark v=1 link=9 moving=0 p=1 brake=-1 epb=0 reg=0"),"{s}");
        assert!(!s.contains("moving=2"));
        assert!(s.contains("ahead=639 spent=5555 peak=430") && !s.contains("ahead=1639") && !s.contains("peak=432"),"{s}");
        assert!(s.contains("seed=3 seen=1 txsoc=54000") && !s.contains("seed=4") && !s.contains("txsoc=99999"),"{s}");
        assert!(!s.contains("event=46 a=91") && !s.contains("ok=15") && !s.contains("private") && !s.contains("elapsed=501"));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn developer_key_receipts_exclude_coordinates_names_and_arbitrary_payloads() {
        use crate::logd::{BasicFilter, DetailFilter, Filter, Start};
        let dir = std::env::temp_dir().join(format!("dcore-key-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
        let mut detail = DetailFilter::open(&dir, &Start::default()).unwrap();
        let good = ["cp,knob,0", "cp,knob,1", "aa,keys,11", "aa,223,down,745,rotate", "aa,224,down,6,click", "cp,243,up,9,near"];
        for row in good.iter().chain(["aa,223,up,1,private","aa,223,down,2,rotate,x=100",
                "aa,223,up,16777216,failed","aa,223,up,01012345678,failed",
                "aa,220,up,3,input","cp,243,up,2,near,private","cp,knob,2","cp,knob,1,private"].iter()) {
            let line=format!("12-20 21:57:24.420 1042 101 I DanpungLane: labkey v=2 {row}");
            basic.feed_line(line.as_bytes()).unwrap();
            detail.feed_line(line.as_bytes()).unwrap();
        }
        assert_eq!(basic.finish(None),0);
        assert_eq!(detail.finish(None),0);
        for filename in ["events.txt", "detail.txt"] {
            let text=std::fs::read_to_string(dir.join(filename)).unwrap();
            let mut kept=0;
            for line in text.lines().filter(|l|l.contains("labkey")) {
                assert!(good.iter().any(|v|line.ends_with(v)),"{line}");
                assert_eq!(crate::logd::export_line(filename,line.as_bytes()),line.as_bytes());
                kept+=1;
            }
            assert_eq!(kept,good.len(),"{filename} {text}");
            assert!(!text.contains("private"));
        }
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn autoplay_outcome_is_an_event_with_exact_numbers_only() {
        use crate::logd::{BasicFilter, Filter, Start};
        let dir = std::env::temp_dir().join(format!("dcore-aaplay-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut filter = BasicFilter::open(&dir, &Start::default()).unwrap();
        let good = "aaplay v=1 gen=3 try=1 res=1 step=4 ms=1604 wl=0 guard=65 focus=1 held=1 play=0";
        let edge = "aaplay v=1 gen=16777215 try=2 res=10 step=2 ms=999999 wl=2 guard=-1 focus=-1 held=-1 play=-1";
        let mut rows = vec![format!("dp src=aa {good}"),
                            format!("2026-12-20 21:57:24.420 t=1796045714747 up=104235 src=aa {edge}")];
        for bad in [good.replace("res=1 ", "res=11 "), good.replace("wl=0", "wl=3"), good.replace("ms=1604", "ms=1000000"),
                    good.replace(" held=1", ""), good.replace("gen=3 try=1", "try=1 gen=3"), format!("{good} name=private"),
                    good.replace("v=1", "v=2")] {
            rows.push(format!("dp src=aa {bad}"));
        }
        rows.push(format!("dp src=cp {good}"));
        for row in &rows {
            filter.feed_line(format!("12-20 21:57:24.420 1042 101 I DanpungLane: {row}").as_bytes()).unwrap();
        }
        assert_eq!(filter.finish(None), 0);
        let events = std::fs::read_to_string(dir.join("events.txt")).unwrap();
        let kept: Vec<_> = events.lines().filter(|line| line.contains("aaplay")).collect();
        assert_eq!(kept.len(), 2, "{events}");
        for (line, body) in kept.iter().zip([good, edge]) {
            assert!(line.ends_with(&format!(" I DanpungLane: src=aa {body}")), "{line}");
            assert_eq!(crate::logd::export_line("events.txt", line.as_bytes()), line.as_bytes());
        }
        let nav = std::fs::read_to_string(dir.join("navlog.txt")).unwrap_or_default();
        assert!(!nav.contains("aaplay") && !nav.contains("held=") && !events.contains("private"));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn navigation_diagnostics_accept_only_the_exact_field_sequence() {
        let row = "v=1 seq=10 kind=32774 bytes=579 scan=1 parse=2 level=-1 fields=253 steps=7 lanes=5,5,5,5,5,5,5 dirs=70 shapes=70 recfields=70 unknown=3 overflow=0 tagcap=0 tags=3.9.0.1,2.15.2.2 psteps=7 planes=5,5,5,5,5,5,5 pdirs=70 prec=17 selected=0 frame=1 gate=2 output=2";
        assert!(nav_diag_ok(row.as_bytes()));
        for bad in [
            row.replace("3.9.0.1", "3.9.0.1.2"),
            row.replace("3.9.0.1", "3.9.1"),
            row.replace("3.9.0.1", "3.0.0.1"),
            row.replace(" psteps=7", ""),
            row.replace("gate=2", "gate=3"),
            format!("{row} output=1"),
            format!("{row} address=hidden"),
        ] {
            assert!(!nav_diag_ok(bad.as_bytes()), "{bad}");
        }
        assert!(cp_diag_ok(b"v=1 seq=9 stage=3 at=1 reason=1"));
        assert!(!cp_diag_ok(b"v=1 seq=9 stage=3 at=1 reason=1 spare=1"));
        assert!(nav_legacy_ok(b"v=1 seq=2 suppressed=1"));
        assert!(!nav_legacy_ok(b"v=1 seq=2 suppressed=1 extra=4"));
    }

    #[test]
    fn optional_guidance_records_require_closed_numeric_fields() {
        let turn = "v=1 seq=33 rev=16777215 step=5 type=2 base=300 target=8 view=1000 age=1000 kmh=60 wait=12000 why=3 tx=0";
        assert!(fixed_fields(NAVFILTER, turn.replace("why=3", "why=5").as_bytes()));
        assert!(!fixed_fields(NAVFILTER, turn.replace("why=3", "why=6").as_bytes()));
        for bad in [turn.replace("age=1000", "age=600001"), turn.replace("target=8", "target=road"),
            turn.replace("kmh=60", "kmh=511"), turn.replace("wait=12000", "wait=15001")] {
            assert!(!fixed_fields(NAVFILTER, bad.as_bytes()));
        }
        let bar = "v=1 seq=2 path=1 old=12 new=82 why=1 tx=2";
        for (kind, row) in [(NAVFILTER, turn), (BAR_RESULT, bar)] {
            assert!(fixed_fields(kind, row.as_bytes()));
            for bad in [row.replace("tx=", "tx=3"), row.replace("seq=", "seq=0"),
                row.replace("why=", "why=unknown"), format!("{row} to=road")] {
                assert!(!fixed_fields(kind, bad.as_bytes()), "{bad}");
            }
        }
    }

    #[test]
    fn pp_state_requires_the_complete_numeric_snapshot() {
        let row = "v=1 src=1 seq=2 lost=0 sec=38 ms=201 ev=2 sel=1 gen=1 target=1 phase=1 confirmed=0 queued=0 other=0 spp=0 cp=1 cps=3 aa=0 aas=0 same=0";
        assert!(fixed_fields(PPSTATE, row.as_bytes()));
        for bad in [row.replace("src=1", "src=0"), row.replace("ms=201", "ms=1000"),
                    row.replace("cp=1", "cp=phone"), row.replace("ev=2", "ev=15"),
                    row.replace(" same=0", ""), format!("{row} extra=1")] {
            assert!(!fixed_fields(PPSTATE, bad.as_bytes()));
        }
    }

    #[test]
    fn grammars() {
        assert!(guide_tuple(b"1;123;1;2;5;0;7;2;2;7;1;9"));
        assert!(!guide_tuple(b"1;0123;1;2;5;0;7;2;2;7;1;9"));
        assert!(byte_list(b"") && byte_list(b"a,1f") && !byte_list(b"a,,1"));
        assert!(arrow_list(b"1.2.ff") && !arrow_list(b"1.2"));
        assert!(frame_other(b"-") && frame_other(b"12:ab") && !frame_other(b""));
        assert!(remain_value(b"off") && remain_value(b"1,2,3,4") && !remain_value(b"1,2,3"));
        assert!(log_int(b"-") && log_int(b"-12") && !log_int(b"012"));
        assert!(has_vin(b"x=TEST851CGLU177330") && !has_vin(b"IllegalStateExceptionX"));
        assert_eq!(mac_mask(b"a=AA:BB:CC:DD:EE:FF;"), b"a=<MAC>;");
        assert!(safe_symbol(b"com.android.Foo") && !safe_symbol(b"com.android.Foo!x") && !safe_symbol(b"org.Foo"));
        assert!(module_path(b"/system/lib/libc.so") && !module_path(b"/data/lib/libc.so"));
    }

    #[test]
    fn display() {
        assert_eq!(display_diag(b"DanpungTheme", b"I", b"cpuisync v=1 seq=4 cmd=19 ui=99 map=-1").as_deref(), Some(&b"cpuisync v=1 seq=4 cmd=19 ui=99 map=-1"[..]));
        assert_eq!(display_diag(b"DanpungTheme", b"I", b"cpuisync v=1 seq=4 cmd=19 ui=1 map=1 pref=2").as_deref(), Some(&b"cpuisync v=1 seq=4 cmd=19 ui=1 map=1 pref=2"[..]));
        assert!(display_diag(b"DanpungTheme", b"I", b"cpuisync v=1 seq=4 cmd=19 ui=1 map=1 pref=3").is_none());
        assert!(display_diag(b"DanpungTheme", b"I", b"cpuisync v=1 seq=0 cmd=19 ui=99 map=-1").is_none());
        assert_eq!(display_diag(b"TccCarPlay", b"I", b" [AirPlay] ### danpung-appearance target=1 mode=0 setting=2 serial=5 status=0").as_deref(), Some(&b"### danpung-appearance target=1 mode=0 setting=2 serial=5 status=0"[..]));
        assert!(display_diag(b"TccCarPlay", b"I", b" [AirPlay] ### danpung-appearance target=2 mode=1 setting=0 serial=5 status=-0").is_none());
        assert!(nav_main_ok(b"v=1 seq=1 kind=1 type=2 primary=-1 event=3 side=0 scope=1 decision=3 meters=400"));
        assert!(cp_diag_ok(b"v=1 seq=5 stage=11 index=0 st=1 pos=2 na=1 a0=-5 a1=0 a2=1 nh=0 h0=0 h1=0 h2=0 ok=1"));
        assert!(!cp_diag_ok(b"v=1 seq=5 stage=12 msg=3 n=0 ids=0 tint=0 tstr=0 tbyt=0 toth=0 hi=0 hid=0 rep=1 chg=0"));
    }
}
