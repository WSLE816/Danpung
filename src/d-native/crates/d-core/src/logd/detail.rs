// SPDX-License-Identifier: GPL-3.0-or-later
//! `detailfilter.sh` 바이트 패리티 포트. 셸 원본이 오라클이며 문장 순서·부작용·카운터 증가 순서를 그대로 따른다.
//!
//! ARM 크기를 줄이려고 `case` 규칙은 정적 표(glob 패턴·리터럴)와 공용 해석 루프로 둔다. 표의 순서가 셸 `case`의
//! 분기 순서다(앞선 행이 이긴다). 패턴 문법은 `glob::gm`과 같고 셸 따옴표 안의 `[`·`*`는 `\`로 이스케이프했다.
//!
//! `epoch2`(두 번째 링 토큰)가 있으면 `Gate::second`로 넘겨 그 링의 마커도 센다. 비어 있으면 셸과 같다.

use super::glob::gm;
use super::literals::Literals;
use super::shared as sh;
use super::shared::{Gate, Nav, B};
use super::{FeedStatus, Filter, Start};
use std::{
    borrow::Cow,
    ffi::OsStr,
    fs,
    io::Write,
    os::unix::{ffi::OsStrExt, fs::OpenOptionsExt},
    path::{Path, PathBuf},
};

#[path = "export_cache.rs"]
mod export_cache;
pub(crate) use export_cache::{
    closed_detail_cache, revoke_detail_cache, set_detail_cache_parked, settle_detail_cache,
};
pub(crate) use export_cache::DIR as DETAIL_CACHE_DIR;

pub(crate) fn cache_finished_detail(segment: &Path) {
    export_cache::enqueue(&segment.join("detail.txt"));
}

type S = &'static [u8];

const FILE_CAP: i32 = 2_097_152;
const FILE_LINES_CAP: i32 = 32_768;
const FILE_COUNT: usize = 8;
const BURST: i32 = 3000;
const IAP_BURST: i32 = 1500;
const WIRELESS_LINES_PER_SECOND: u8 = 10;
const SESS_CAP: i32 = 1024;
const PCM_KEYS: usize = 40;

// ---------------------------------------------------------------- 바이트 도우미(호출마다 인라인되지 않게 한 번만 둔다)

#[inline(never)]
fn has(h: &[u8], n: &[u8]) -> bool {
    sh::has(h, n)
}
#[inline(never)]
fn has2(h: &[u8], a: &[u8], b: &[u8]) -> bool {
    sh::has2(h, a, b)
}
#[inline(never)]
fn sw(h: &[u8], n: &[u8]) -> bool {
    h.starts_with(n)
}
#[inline(never)]
fn ew(h: &[u8], n: &[u8]) -> bool {
    h.ends_with(n)
}
#[inline(never)]
fn before<'a>(s: &'a [u8], n: &[u8]) -> &'a [u8] {
    sh::before(s, n)
}
#[inline(never)]
fn after<'a>(s: &'a [u8], n: &[u8]) -> &'a [u8] {
    sh::after(s, n)
}
#[inline(never)]
fn before_last<'a>(s: &'a [u8], n: &[u8]) -> &'a [u8] {
    sh::before_last(s, n)
}
#[inline(never)]
fn after_last<'a>(s: &'a [u8], n: &[u8]) -> &'a [u8] {
    sh::after_last(s, n)
}
#[inline(never)]
fn chop<'a>(s: &'a [u8], n: &[u8]) -> &'a [u8] {
    s.strip_prefix(n).unwrap_or(s)
}
#[inline(never)]
fn chop_end<'a>(s: &'a [u8], n: &[u8]) -> &'a [u8] {
    s.strip_suffix(n).unwrap_or(s)
}
#[inline(never)]
fn digits(s: &[u8]) -> bool {
    sh::digits(s)
}
#[inline(never)]
fn lower(s: &[u8]) -> B {
    s.to_ascii_lowercase()
}
/// 여러 조각을 버퍼 끝에 붙인다.
#[inline(never)]
fn push(o: &mut B, parts: &[&[u8]]) {
    for p in parts {
        o.extend_from_slice(p);
    }
}
#[inline(never)]
fn cat(parts: &[&[u8]]) -> B {
    let mut o = B::new();
    push(&mut o, parts);
    o
}
fn at(s: &[u8], i: usize) -> u8 {
    s.get(i).copied().unwrap_or(0)
}
/// `${s:a:n}`.
fn sub(s: &[u8], a: usize, n: usize) -> &[u8] {
    let a = a.min(s.len());
    s.get(a..a.saturating_add(n).min(s.len())).unwrap_or_default()
}
#[inline(never)]
fn run(s: &[u8], i: usize, f: fn(u8) -> bool) -> usize {
    s.get(i..).unwrap_or_default().iter().take_while(|&&c| f(c)).count()
}
fn ifs(c: &u8) -> bool {
    matches!(c, b' ' | b'\t' | b'\n')
}
/// `set -- $s`의 n번째(0부터) 단어.
#[inline(never)]
fn wn(s: &[u8], n: usize) -> &[u8] {
    s.split(ifs).filter(|w| !w.is_empty()).nth(n).unwrap_or_default()
}
/// `$#`.
#[inline(never)]
fn wc(s: &[u8]) -> usize {
    s.split(ifs).filter(|w| !w.is_empty()).count()
}
/// `${4%:}`.
fn tag_of(head: &[u8]) -> &[u8] {
    chop_end(wn(head, 3), b":")
}
#[inline(never)]
fn first_gm(s: &[u8], l: &[S]) -> Option<usize> {
    l.iter().position(|p| gm(s, p))
}
/// 1..n자리 숫자.
#[inline(never)]
fn dig_le(s: &[u8], n: usize) -> bool {
    digits(s) && s.len() <= n
}
fn hexc(c: u8) -> bool {
    c.is_ascii_hexdigit()
}
fn digc(c: u8) -> bool {
    c.is_ascii_digit()
}
fn sepc(c: u8) -> bool {
    matches!(c, b':' | b'_' | b'-')
}
/// `[0-9A-Fa-f*:_-]`.
fn s2c(c: u8) -> bool {
    hexc(c) || c == b'*' || sepc(c)
}
fn zeroc(c: u8) -> bool {
    c == b'0'
}
/// `${v##+(0)}`.
fn strip0(v: &[u8]) -> &[u8] {
    v.get(run(v, 0, zeroc)..).unwrap_or_default()
}

/// 힙 없는 10진 표기.
struct Nb([u8; 12], usize);
impl Nb {
    fn s(&self) -> &[u8] {
        self.0.get(self.1..).unwrap_or_default()
    }
}
#[inline(never)]
fn nb(v: i32) -> Nb {
    let mut o = Nb([0; 12], 12);
    let mut u = v.unsigned_abs();
    loop {
        o.1 -= 1;
        if let Some(c) = o.0.get_mut(o.1) {
            *c = b'0' + (u % 10) as u8;
        }
        u /= 10;
        if u == 0 {
            break;
        }
    }
    if v < 0 {
        o.1 -= 1;
        if let Some(c) = o.0.get_mut(o.1) {
            *c = b'-';
        }
    }
    o
}

/// 재시작 때 문자열로 복원된 값은 첫 산술 전까지 그대로 출력한다(`007`은 `007`).
#[derive(Clone, Default)]
struct Ctr {
    v: i32,
    raw: Option<B>,
}

impl Ctr {
    fn word(s: &[u8]) -> Self {
        Ctr { v: sh::num(s), raw: Some(s.to_vec()) }
    }
    #[inline(never)]
    fn add(&mut self, n: i32) {
        self.v = self.v.wrapping_add(n);
        self.raw = None;
    }
    fn inc(&mut self) {
        self.add(1);
    }
    #[inline(never)]
    fn out(&self, o: &mut B) {
        match &self.raw {
            Some(r) => o.extend_from_slice(r),
            None => sh::put(o, self.v),
        }
    }
}

// 카운터 색인(통계 키 순서).
const INPUT: usize = 0;
const STORED: usize = 1;
const STORED_BYTES: usize = 2;
const ROTATIONS: usize = 3;
const RING_LINES: usize = 4;
const RING_BYTES: usize = 5;
const RATE_DROPPED: usize = 6;
const IAP_DROPPED: usize = 7;
const BLANK: usize = 8;
const SESS_EXEMPT: usize = 9;
const SIGNALS: usize = 10;
const SIGNAL_REPEATS: usize = 11;
const HUD_AV_DROPPED: usize = 12;
const RECONNECT_DROPPED: usize = 13;
const WITHHELD: usize = 14;
const MASKED: usize = 15;
const NAMED: usize = 16;
const DUMPS: usize = 17;
const AM_DROPPED: usize = 18;
const SHAPE: usize = 19;
const CUT: usize = 20;
const SKIPPED: usize = 21;
const WRITE_FAILED: usize = 22;
const SESS: usize = 23;
const MAX_LAG: usize = 24;
const RESTARTS: usize = 25;
const NCTR: usize = 26;

const NAMES: [S; NCTR] = [
    b"input_lines",
    b"stored_lines",
    b"stored_bytes",
    b"rotations",
    b"rotated_out_lines",
    b"rotated_out_bytes",
    b"rate_dropped",
    b"rate_dropped_iap2",
    b"blank_dropped",
    b"session_exempt",
    b"signal_lines",
    b"signal_repeats",
    b"hud_av_dropped",
    b"reconnect_dropped",
    b"withheld_lines",
    b"masked_lines",
    b"name_lines",
    b"dump_dropped",
    b"am_dropped",
    b"shape_rejected",
    b"cut_lines",
    b"skipped_lines",
    b"write_failed",
    b"session_lines",
    b"max_lag_s",
    b"restarts",
];

/// PCM 이벤트 슬롯 하나(`PCM_*[_id]`).
#[derive(Clone, Default)]
struct Pcm {
    total: Ctr,
    seen: [u8; 11],
    samples: i32,
    prev: B,
    last: Option<[u8; 18]>,
    val: B,
    code: u8,
    kind: i32,
    w: B,
    end: B,
}

/// PCM 사유: (`proto group why`, 사건 번호). 앞 다섯은 group=pcm.
const PCM_EV: [(S, u8); 9] = [
    (b"cp pcm navi_start", 0),
    (b"cp pcm alt_late", 1),
    (b"cp pcm worker_start", 2),
    (b"cp pcm worker_stop", 3),
    (b"cp pcm wait_usec", 4),
    (b"cp audio wait_status", 4),
    (b"cp audio pcm_open_retry", 5),
    (b"cp audio pcm_open_fail", 6),
    (b"cp audio pcm_write", 7),
];

pub struct DetailFilter {
    memory: Option<Box<super::recent::More>>,
    projection: Box<super::BasicFilter>,
    dir: PathBuf,
    faults: Option<PathBuf>,
    ring: Option<fs::File>,
    c: [Ctr; NCTR],
    fl: Vec<Option<Ctr>>,
    fb: Vec<Option<Ctr>>,
    first: B,
    last: B,
    processed: B,
    epoch: bool,
    gate: Gate,
    replay: Option<[Gate; 2]>,
    live_row: bool,
    inc: bool,
    reattach: Option<B>,
    sess_rows: i32,
    stamp: [u8; 18],
    row: B,
    hud_min: [u8; 11],
    hud: [u8; 128],
    rec_min: [u8; 11],
    rec: [u8; 128],
    sig: [[u8; 11]; 96],
    pcm_next: i32,
    pcm_dirty: bool,
    pcm_min: [u8; 11],
    pcm: Vec<Pcm>,
    thr: [B; 8],
    pid: [i32; 8],
    bound: [i32; 8],
    frows: [i32; 8],
    fsec: Option<[u8; 14]>,
    nav: Nav,
    nav_ret: B,
    nav_tr: B,
    tokens: i32,
    iap: i32,
    sec: Option<[u8; 14]>,
    sec_t: i32,
    alt: i32,
    tier0_counts: [u16; 16],
    wireless_lines: u8,
    touch_ev_sec: u16,
    media_v3_min: [u8; 11],
    media_v3_count: u8,
    need: bool,
}

fn arr<const N: usize>(s: &[u8]) -> [u8; N] {
    let mut a = [0u8; N];
    for (d, c) in a.iter_mut().zip(s) {
        *d = *c;
    }
    a
}

// ---------------------------------------------------------------- 식별자 모양(마스킹)

fn mac_at(s: &[u8], i: usize) -> bool {
    s.len() >= i + 17 && (0..17).all(|k| if k % 3 == 2 { sepc(at(s, i + k)) } else { hexc(at(s, i + k)) })
}
fn pmac_at(s: &[u8], i: usize) -> bool {
    hexc(at(s, i)) && hexc(at(s, i + 1)) && sepc(at(s, i + 2)) && (hexc(at(s, i + 3)) || at(s, i + 3) == b'*') && at(s, i + 4) == b'*'
}
fn hs(c: u8) -> bool {
    hexc(c) || c == b'*'
}
fn pmac2_at(s: &[u8], i: usize) -> bool {
    at(s, i) == b'*' && at(s, i + 1) == b'*' && sepc(at(s, i + 2)) && hs(at(s, i + 3)) && hs(at(s, i + 4)) && sepc(at(s, i + 5))
}
fn star3_at(s: &[u8], i: usize) -> bool {
    at(s, i) != b'*' && i < s.len() && sub(s, i + 1, 3) == b"***"
}
fn d9_at(s: &[u8], i: usize) -> bool {
    run(s, i, digc) >= 9
}
fn hex16_at(s: &[u8], i: usize) -> bool {
    run(s, i, hexc) >= 16
}
fn x12_at(s: &[u8], i: usize) -> bool {
    at(s, i) == b'0' && matches!(at(s, i + 1), b'x' | b'X') && run(s, i + 2, hexc) >= 12
}
fn ll6_at(s: &[u8], i: usize) -> bool {
    matches!(at(s, i), b'f' | b'F') && matches!(at(s, i + 1), b'e' | b'E') && sub(s, i + 2, 3) == b"80:"
}
fn serial_at(s: &[u8], i: usize) -> bool {
    sub(s, i, 6).eq_ignore_ascii_case(b"serial")
}
fn serial_sep_at(s: &[u8], i: usize) -> bool {
    serial_at(s, i) && matches!(at(s, i + 6), b'=' | b':')
}
#[inline(never)]
fn any_at(s: &[u8], f: fn(&[u8], usize) -> bool) -> bool {
    (0..s.len()).any(|i| f(s, i))
}
fn d6_at(s: &[u8], i: usize) -> bool {
    hex_pairs(s, i, 6)
}
fn d8_at(s: &[u8], i: usize) -> bool {
    hex_pairs(s, i, 8)
}
fn hex_pairs(s: &[u8], i: usize, n: usize) -> bool {
    (0..n).all(|k| hexc(at(s, i + 3 * k)) && hexc(at(s, i + 3 * k + 1)) && (k + 1 == n || at(s, i + 3 * k + 2) == b' '))
}
/// `*' '[0-9A-F][0-9A-F][0-9A-F][0-9A-F]':  '[0-9A-F][0-9A-F]' '*`.
fn dump_at(s: &[u8], i: usize) -> bool {
    let u = |c: u8| c.is_ascii_digit() || (b'A'..=b'F').contains(&c);
    at(s, i) == b' ' && (1..5).all(|k| u(at(s, i + k))) && sub(s, i + 5, 3) == b":  " && u(at(s, i + 8)) && u(at(s, i + 9)) && at(s, i + 10) == b' '
}
fn b64c(c: u8) -> bool {
    c.is_ascii_alphanumeric() || c == b'+' || c == b'/'
}
fn b64_at(s: &[u8], i: usize) -> bool {
    run(s, i, b64c) >= 40
}

// `${w//pat/rep}` 길이 함수: 각 위치에서 가장 긴 일치(0이면 없음).
fn m_mac(s: &[u8], i: usize) -> usize {
    if mac_at(s, i) {
        17
    } else {
        0
    }
}
/// `HH[:_-]*([0-9A-Fa-f:_-])[*]*([0-9A-Fa-f*:_-])`.
fn m_pmac(s: &[u8], i: usize) -> usize {
    if !(hexc(at(s, i)) && hexc(at(s, i + 1)) && sepc(at(s, i + 2))) {
        return 0;
    }
    let n = run(s, i + 3, s2c);
    if sub(s, i + 3, n).contains(&b'*') {
        3 + n
    } else {
        0
    }
}
/// `*([0-9A-Fa-f*:_-])[*][*][:_-][0-9A-Fa-f*][0-9A-Fa-f*][:_-]*([0-9A-Fa-f*:_-])`.
fn m_pmac2(s: &[u8], i: usize) -> usize {
    let n = run(s, i, s2c);
    if any_at(sub(s, i, n), pmac2_at) {
        n
    } else {
        0
    }
}
fn m_hex16(s: &[u8], i: usize) -> usize {
    let n = run(s, i, hexc);
    if n >= 16 {
        n
    } else {
        0
    }
}
fn m_x12(s: &[u8], i: usize) -> usize {
    if x12_at(s, i) {
        2 + run(s, i + 2, hexc)
    } else {
        0
    }
}
fn ll6c(c: u8) -> bool {
    hexc(c) || c == b':' || c == b'.'
}
fn m_ll6(s: &[u8], i: usize) -> usize {
    if ll6_at(s, i) {
        5 + run(s, i + 5, ll6c)
    } else {
        0
    }
}
fn m_d9(s: &[u8], i: usize) -> usize {
    let n = run(s, i, digc);
    if n >= 9 {
        n
    } else {
        0
    }
}

type At = fn(&[u8], usize) -> bool;
type M = fn(&[u8], usize) -> usize;

/// 짧은 단어 치환 순서(`mask_line`). star_name은 세 번째 다음에 끼운다.
const REPL: [(At, M, S); 7] = [
    (mac_at, m_mac, b"<MAC>"),
    (pmac_at, m_pmac, b"<MAC>"),
    (pmac2_at, m_pmac2, b"<MAC>"),
    (hex16_at, m_hex16, b"<HEX>"),
    (x12_at, m_x12, b"0x<ID>"),
    (ll6_at, m_ll6, b"<IPV6LL>"),
    (d9_at, m_d9, b"<NUM>"),
];
/// `*$MAC*|*$PMAC*|*$PMAC2*|*[!*][*][*][*]*|*$D9*|*$HEX16*|*$X12*|*$LL6*`(+ 마지막 칸은 호출자가 고른다).
const RESID: [At; 7] = [mac_at, pmac_at, pmac2_at, d9_at, hex16_at, x12_at, ll6_at];
const IDS: [At; 9] = [mac_at, pmac_at, pmac2_at, star3_at, d9_at, hex16_at, x12_at, ll6_at, serial_at];

// Cheap single pass for the full-row gate. Test only shapes whose
// indispensable bytes or runs are present. Actual replacements retain
// their original order and the independent residual check.
pub(super) fn has_identifier(line: &[u8]) -> bool {
    let bits = mask_candidates(line, true);
    bits & MASK_SERIAL != 0
        || bits & MASK_NAME != 0 && any_at(line, star3_at)
        || REPL.iter().enumerate().any(|(k, (detect, _, _))| {
            bits & (1 << k) != 0 && any_at(line, *detect)
        })
}

#[inline(never)]
fn any_id(s: &[u8], l: &[At]) -> bool {
    l.iter().any(|f| any_at(s, *f))
}

#[inline(never)]
fn rep(s: &[u8], r: &[u8], m: M) -> B {
    let mut o = B::with_capacity(s.len() + 8);
    let mut i = 0;
    while i < s.len() {
        let k = m(s, i);
        if k > 0 {
            o.extend_from_slice(r);
            i += k;
        } else {
            o.push(at(s, i));
            i += 1;
        }
    }
    o
}

// ---------------------------------------------------------------- 검증 · 변환 도우미

/// `display_uint`.
fn display_uint(n: &[u8], limit: &[u8]) -> bool {
    let ok = n == b"0" || (digits(n) && at(n, 0) != b'0');
    ok && (n.len() < limit.len() || (n.len() == limit.len() && n <= limit))
}

/// 단어 `key=value`의 값(접두가 다르면 None).
fn kv<'a>(w: &'a [u8], key: &[u8]) -> Option<&'a [u8]> {
    w.strip_prefix(key)
}

/// `display_diag`: 정리·검증된 본문(`DISPLAY_DIAG`).
fn diag(tag: &[u8], level: &[u8], body: &[u8]) -> Option<B> {
    let mut b: &[u8] = body;
    let t = matches!(tag, b"TccCarPlay");
    if t && level.len() == 1 && has(b"VDIWEF", level) {
        b = sh::trim_end(chop(sh::trim_start(b), b"[AirPlay] "));
    } else if tag == b"DanpungLane" && level == b"I" {
        if lane_stamp(b) {
            b = after(b, b" src=aa ");
        }
    } else if !(tag == b"DanpungTheme" && level == b"I") {
        return None;
    }
    if !sh::canon(b) {
        return None;
    }
    let n = wc(b);
    let w = |i| wn(b, i);
    let ui = |v: Option<&[u8]>| matches!(v, Some(b"-1" | b"99" | [b'0'..=b'9']));
    let st = |v: Option<&[u8]>| matches!(v, Some(b"-10" | b"-1" | b"0" | b"1" | b"99" | [b'1'..=b'8', b'0'..=b'9']));
    let ok = if tag == b"DanpungTheme" && sw(b, b"cpuisync v=1 seq=") {
        // 6단어(기본) 또는 7번째 토큰 pref=0|1|2|9|99; 정규 공백이면 패턴의 별표 구간은 seq 단어 안에 갇힌다.
        (n == 6 || (n == 7 && matches!(kv(w(6), b"pref="), Some(b"0" | b"1" | b"2" | b"9" | b"99"))))
            && w(3) == b"cmd=19"
            && ui(kv(w(4), b"ui="))
            && ui(kv(w(5), b"map="))
            && seq_ok(w(2), b"2147483647")
    } else if tag == b"DanpungLane" && sw(b, b"aacompact v=1 seq=") {
        n == 7
            && seq_ok(w(2), b"99999999")
            && [(3, &b"vid="[..]), (4, b"reg="), (5, b"surf=")].iter().all(|&(i, k)| {
                kv(w(i), k).is_some_and(|d| has(d, b"x") && display_uint(before_last(d, b"x"), b"65535") && display_uint(after(d, b"x"), b"65535"))
            })
            && kv(w(6), b"dpi=").is_some_and(|d| display_uint(d, b"65535"))
    } else if t && sw(b, b"### danpung-info-appear night=") {
        n == 6
            && matches!(kv(w(2), b"night="), Some(b"-1" | b"0" | b"1"))
            && matches!(kv(w(3), b"set="), Some([b'0'..=b'2']))
            && st(kv(w(4), b"stock_nm="))
            && st(kv(w(5), b"stock_ad="))
    } else if t && sw(b, b"### danpung-appearance target=") {
        n == 7
            && matches!(kv(w(2), b"target="), Some(b"0" | b"1" | b"2" | b"3"))
            && matches!(kv(w(3), b"mode="), Some([b'0'..=b'1']))
            && matches!(kv(w(4), b"setting="), Some([b'0'..=b'2']))
            && kv(w(5), b"serial=").is_some_and(|s| s != b"0" && display_uint(s, b"134217727"))
            && kv(w(6), b"status=").is_some_and(|s| match s.strip_prefix(b"-") {
                Some(b"0") => false,
                Some(d) => display_uint(d, b"2147483648"),
                None => display_uint(s, b"2147483647"),
            })
    } else {
        false
    };
    ok.then(|| b.to_vec())
}

fn seq_ok(w: &[u8], limit: &[u8]) -> bool {
    kv(w, b"seq=").is_some_and(|s| s != b"0" && display_uint(s, limit))
}

/// `[0-9]{4}-[0-9]{2}-[0-9]{2}' '[0-9]{2}:[0-9]{2}:[0-9]{2}.[0-9]{3}' t='+([0-9])' up='+([0-9])' src=aa aacompact '*`.
fn lane_stamp(b: &[u8]) -> bool {
    const SHAPE: &[u8] = b"dddd-dd-dd dd:dd:dd.ddd t=";
    if b.len() < SHAPE.len() || !SHAPE.iter().zip(b).all(|(&p, &c)| if p == b'd' { c.is_ascii_digit() } else { p == c }) {
        return false;
    }
    let mut r = b.get(SHAPE.len()..).unwrap_or_default();
    let n = run(r, 0, digc);
    r = r.get(n..).unwrap_or_default();
    if n == 0 || !sw(r, b" up=") {
        return false;
    }
    r = chop(r, b" up=");
    let n = run(r, 0, digc);
    n > 0 && sw(r.get(n..).unwrap_or_default(), b" src=aa aacompact ")
}

/// `sess_number`.
fn sess_number(x: &[u8]) -> B {
    let n = sh::trim_start(x);
    let d = chop(n, b"-");
    if dig_le(d, 5) {
        n.to_vec()
    } else {
        b"-1".to_vec()
    }
}

const HUD_MODES: [(S, u8); 21] = [
    (b"NAVIGATION", 96),
    (b"DIPO", 115),
    (b"GPM", 116),
    (b"BLUETOOTH STREAMING", 54),
    (b"FM1", 2),
    (b"FM2", 3),
    (b"AM", 4),
    (b"USB Audio", 49),
    (b"QQ MUSIC", 56),
    (b"MUSIC STREAMING", 130),
    (b"GENIE", 131),
    (b"GENIE STREAMING", 131),
    (b"GENIE MUSIC", 131),
    (b"MELON", 132),
    (b"MELON STREAMING", 132),
    (b"MELON MUSIC", 132),
    (b"FLO", 133),
    (b"JIOSAAVN STREAMING", 133),
    (b"VIBE", 134),
    (b"VIBE STREAMING", 134),
    (b"VIBE MUSIC", 134),
];

/// `hud_av_mode`.
fn hud_av_mode(x: &[u8]) -> i32 {
    if let Some(m) = HUD_MODES.iter().find(|m| m.0 == x) {
        return i32::from(m.1);
    }
    if dig_le(x, 3) {
        sh::num(x)
    } else {
        -1
    }
}

/// `hud_av_len`.
fn hud_av_len(x: &[u8]) -> i32 {
    if dig_le(x, 4) {
        sh::num(x)
    } else {
        -1
    }
}

/// `t` = `true|false` + x + `true|false` + `)`; 세 조합만(false/false 제외).
fn tri(t: &[u8], x: &[u8]) -> Option<(i32, i32)> {
    let tf = |s: &[u8]| -> Option<(i32, usize)> {
        if sw(s, b"true") {
            Some((1, 4))
        } else if sw(s, b"false") {
            Some((0, 5))
        } else {
            None
        }
    };
    let (b, n) = tf(t)?;
    let r = t.get(n..)?.strip_prefix(x)?;
    let (c, m) = tf(r)?;
    (r.get(m..)? == b")" && b + c > 0).then_some((b, c))
}

fn wordc(c: u8) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, b'.' | b'_' | b'-')
}

/// `mask_value`: 바뀐 값(`MV`) 또는 None.
fn mask_value(v0: &[u8]) -> Option<B> {
    let lead = matches!(at(v0, 0), b'[' | b'(' | b'"' | b'\'') as usize;
    let v = v0.get(lead..).unwrap_or_default();
    let l = lower(v);
    let kw = |k: &[u8]| l.as_slice() == k || (sw(&l, k) && l.len() > k.len() && !wordc(at(&l, k.len())));
    if l.is_empty() || sw(&l, b"<") || l == b"none" || kw(b"true") || kw(b"false") || kw(b"null") {
        return None;
    }
    let n = run(v, 0, wordc);
    if n == 0 {
        return None;
    }
    Some(cat(&[sub(v0, 0, lead), b"<SERIAL>", v.get(n..).unwrap_or_default()]))
}

/// `star_name`.
fn star_name(w: &[u8]) -> Option<B> {
    let a = before(w, b"***");
    let n = a.iter().rev().take_while(|c| !b"([{<=:,;\"*/".contains(c)).count();
    if n == 0 {
        return None;
    }
    let z = after(w, b"***");
    Some(cat(&[sub(a, 0, a.len() - n), b"<NAME>", z.get(run(z, 0, |c| c == b'*')..).unwrap_or_default()]))
}

fn keyc(c: u8) -> bool {
    c.is_ascii_lowercase() || c == b'_'
}

/// `*serial*([a-z_])[=:]`로 끝나는 접두들의 구분자 위치. `last`면 가장 뒤, 아니면 뒤에 한 글자 이상 남는 첫 위치.
fn serial_key(l: &[u8], last: bool) -> Option<usize> {
    let mut best = None;
    for q in 0..l.len() {
        if sub(l, q, 6) == b"serial" {
            let j = q + 6 + run(l, q + 6, keyc);
            if matches!(at(l, j), b'=' | b':') {
                if !last && j + 1 < l.len() {
                    return Some(j);
                }
                best = Some(j);
            }
        }
    }
    best.filter(|_| last)
}

// ---------------------------------------------------------------- 규칙 표

/// 세션 줄(`sess_note`): (LINE 패턴, `proto ev why`, 값 추출 열쇠, 열쇠 뒤 끊는 글자, b 값).
/// 열쇠가 비면 값 없음, `=`로 시작하면 그 뒤가 상수 값이다.
const SESS_T: [(S, S, S, S, S); 17] = [
    (b"*\\[ CarPlayService ] onSessionCreated()*", b"cp created -", b"", b"", b""),
    (b"*\\[ CarPlayService ] onSessionInitialized()*", b"cp initialized -", b"", b"", b""),
    (b"*\\[ CarPlayService ] onSessionFailed()*", b"cp end failed", b"", b"", b""),
    (b"*\\[ CarPlayService ] onSessionStarted() : transportType(*", b"cp start -", b"transportType(", b")", b""),
    (b"*\\[ CarPlayService ] onSessionFinalized() : transportType(*", b"cp end finalized", b"transportType(", b")", b""),
    (b"*\\[ CarPlayService ] onSessionFinalized()*", b"cp end finalized", b"=-1", b"", b""),
    (b"*\\[ CarPlayService ] startCarPlay()*", b"cp request start", b"", b"", b""),
    (b"*\\[ CarPlayService ] stopCarPlay()*", b"cp request stop", b"", b"", b""),
    (b"*\\[ CarPlayService ] connectCarPlay()", b"cp request connect", b"", b"", b""),
    (b"*\\[ CarPlayService ] disconnectCarPlay()*", b"cp request disconnect", b"", b"", b""),
    (b"*GalReceiver : ByeByeRequest from phone, reason:*", b"aa end byebye_phone", b"reason:", b"", b""),
    (b"*GalReceiver : ByeByeResponse from phone*", b"aa end byebye_answered", b"", b"", b""),
    (b"*GalReceiverService : MSG_REQ_BYEBYE*", b"aa end byebye_unit", b"", b"", b""),
    (b"*GalReceiver : AA ping timed out!! \\[*", b"aa end ping", b"out!! [", b"]", b""),
    (b"*==> onDisconnected retry=* errno=* session=*", b"aa end disconnect", b"errno=", b" ", b""),
    (b"*Wireless << setGpmStatus: *", b"aa status gpm", b"setGpmStatus: ", b"", b"2"),
    (b"*USB << setGpmStatus: *", b"aa status gpm", b"setGpmStatus: ", b"", b"1"),
];

/// `ll_cp_link_event` 번호 → (신호 id, `proto ev why`). id 0은 표에 없음.
const CPL: [(u8, S); 19] = [
    (0, b""),
    (72, b"cp transport screen_timeout"),
    (73, b"cp screen stopped"),
    (74, b"cp screen started"),
    (75, b"cp transport screen_len"),
    (76, b"cp transport screen_body"),
    (77, b"cp transport screen_dead"),
    (78, b"cp transport keepalive_start"),
    (79, b"cp transport keepalive_stop"),
    (2, b"cp transport keepalive"),
    (80, b"cp transport idle_audio"),
    (0, b""),
    (81, b"cp transport peer_teardown"),
    (0, b""),
    (0, b""),
    (0, b""),
    (82, b"cp transport keepalive_failed"),
    (83, b"wifi link excessive_missing_acks"),
    (84, b"wifi link sta_inactivity"),
];

/// `signal_note` 태그 묶음(1: CarPlay 소문자 본문, 2: hostapd류, 3: Wi-Fi 상태, 4: USB, 5: ActivityManager).
const SIG_TAGS: [(S, u8); 15] = [
    (b"TccCarPlay", 1),
    (b"CarPlayService", 1),
    (b"CarPlay_", 1),
    (b"hostapd", 2),
    (b"WifiMonitor", 2),
    (b"wpa_supplicant", 2),
    (b"WifiService", 3),
    (b"WifiStateMachine", 3),
    (b"PhoneProjection", 3),
    (b"AAProjection", 3),
    (b"UsbHostManager", 4),
    (b"UsbDeviceManager", 4),
    (b"MountService", 4),
    (b"PhoneProjectionService", 4),
    (b"ActivityManager", 5),
];

/// (묶음, 본문 패턴, 신호 id, `proto ev why`).
const SIG: [(u8, S, u8, S); 35] = [
    (1, b"*keepalive*timeout*", 2, b"cp transport keepalive"),
    (1, b"*keepalive*timed out*", 2, b"cp transport keepalive"),
    (1, b"*keepalive*fail*", 2, b"cp transport keepalive"),
    (1, b"*keep-alive*timeout*", 2, b"cp transport keepalive"),
    (1, b"*keep-alive*timed out*", 2, b"cp transport keepalive"),
    (1, b"*keep-alive*fail*", 2, b"cp transport keepalive"),
    (1, b"*rtsp*timeout*", 3, b"cp transport rtsp"),
    (1, b"*rtsp*timed out*", 3, b"cp transport rtsp"),
    (1, b"*rtsp*fail*", 3, b"cp transport rtsp"),
    (1, b"*rtsp*error*", 3, b"cp transport rtsp"),
    (1, b"*socket*timed out*", 4, b"cp transport socket"),
    (1, b"*socket*error*", 4, b"cp transport socket"),
    (1, b"*socket*fail*", 4, b"cp transport socket"),
    (1, b"*connection reset by peer*", 4, b"cp transport socket"),
    (1, b"*broken pipe*", 4, b"cp transport socket"),
    (1, b"*closing  connection from *", 5, b"cp transport closing"),
    (2, b"*AP-STA-DISCONNECTED*", 6, b"wifi link peer_down"),
    (2, b"*CTRL-EVENT-DISCONNECTED*", 6, b"wifi link peer_down"),
    (2, b"*AP-STA-CONNECTED*", 7, b"wifi link peer_up"),
    (2, b"*CTRL-EVENT-CONNECTED*", 7, b"wifi link peer_up"),
    (2, b"*AP-DISABLED*", 8, b"wifi ap disabled"),
    (2, b"*AP-ENABLED*", 9, b"wifi ap enabled"),
    (3, b"*WIFI_AP_STATE_CHANGED*", 10, b"wifi ap state_notice"),
    (3, b"*wlan0: link down*", 11, b"wifi link down"),
    (3, b"*wlan0 link down*", 11, b"wifi link down"),
    (4, b"*USB_DEVICE_DETACHED*", 12, b"usb bus detach"),
    (4, b"*USB device removed*", 12, b"usb bus detach"),
    (4, b"*USB disconnect*", 12, b"usb bus detach"),
    (4, b"*Removed device *", 12, b"usb bus detach"),
    (4, b"*USB reset*", 13, b"usb bus reset"),
    (4, b"*reset USB device*", 13, b"usb bus reset"),
    (4, b"*reset high-speed USB device*", 13, b"usb bus reset"),
    (4, b"*USB_DEVICE_ATTACHED*", 14, b"usb bus attach"),
    (4, b"*Added device *", 14, b"usb bus attach"),
    (5, b"Process * has died*", 0, b"proc exit died"),
];

const PROCS: [S; 5] = [b"com.daudio.app.dipo", b"com.google.android.projection.sink", b"com.tcc.iap2server", b"com.daudio.app.phoneprojection", b"com.android.bluetooth"];

// 재연결 값 종류.
const RV_NONE: u8 = 0;
const RV_MODE: u8 = 1;
const RV_MAIN: u8 = 2;
const RV_BT: u8 = 3;
const RV_SCREEN: u8 = 4;
const RV_HELD: u8 = 5;
const RV_FOCUS: u8 = 6;
const RV_MEDIA2: u8 = 7;
const RV_MEDIA1: u8 = 8;

/// `reconnect_note`: (`TAG/BODY` 패턴, id, `proto ev why`, 값 종류).
const REC: [(S, u8, S, u8); 23] = [
    (b"DanpungMedia/media v=2 *", 0, b"", RV_MEDIA2),
    (b"DanpungMedia/media v=1 src=[12] kind=[0-3] input=[01] auto=[01]", 0, b"", RV_MEDIA1),
    (b"DanpungPPOwner/cp auto arm gen=*", 2, b"cp auto armed", RV_NONE),
    (b"DanpungPPOwner/cp recovery hold screen", 3, b"cp auto hold_screen", RV_NONE),
    (b"DanpungPPOwner/cp recovery hold vehicle audio mode=*", 4, b"cp auto hold_source", RV_MODE),
    (b"DanpungPPOwner/cp recovery hold paused", 5, b"cp auto hold_paused", RV_NONE),
    (b"DanpungPPOwner/cp auto enter fallback Z(0) gen=*", 6, b"cp auto enter", RV_NONE),
    (b"DanpungPPOwner/cp auto enter already_fg gen=*", 7, b"cp auto foreground", RV_NONE),
    (b"DanpungPPOwner/cp auto enter teardown gen=*", 8, b"cp auto enter_blocked", RV_NONE),
    (b"DanpungPPOwner/cp auto enter blocked gen=*", 8, b"cp auto enter_blocked", RV_NONE),
    (b"DanpungPPOwner/cp auto play sent gen=* main=[01]", 9, b"cp auto play", RV_MAIN),
    (b"DanpungPPOwner/cp auto play noop_playing gen=*", 10, b"cp auto playing", RV_NONE),
    (b"DanpungPPOwner/cp auto play focus_denied gen=*", 11, b"cp auto focus_denied", RV_NONE),
    (b"DanpungPPOwner/cp auto play teardown gen=*", 12, b"cp auto play_blocked", RV_NONE),
    (b"DanpungPPOwner/cp auto play blocked gen=*", 12, b"cp auto play_blocked", RV_NONE),
    (b"BTCMService/<> handleBtcmReceivedEvent::: HFP-ACTION_CONNECTION_STATE_CHANGED - *, N: *, P:*, R: *", 13, b"bt profile", RV_BT),
    (b"BTCMService/<> handleBtcmReceivedEvent::: A2DP-ACTION_CONNECTION_STATE_CHANGED - *, N: *, P:*, R: *", 13, b"bt profile", RV_BT),
    (b"CarPlay_/\\[ DipoService ] onChangeScreenMode() Screen: *", 14, b"cp screen mode", RV_SCREEN),
    (b"CarPlay_/\\[ DipoService ] onPlayStartCommand() start DipoActivity", 15, b"cp screen play_command", RV_NONE),
    (b"CarPlay_/\\[ DipoService ] requestMusicStart() mIsMusicAudioFocusGained: *", 16, b"cp focus held", RV_HELD),
    (b"CarPlay_/\\[ DipoService ] *mMusicAudioFocusListener*AudioManager.AUDIOFOCUS_LOSS*", 17, b"cp focus lost", RV_NONE),
    (b"MediaFocusControl/*AudioFocus  requestAudioFocus() from *", 18, b"av focus", RV_FOCUS),
    (b"MediaFocusControl/*AudioFocus  abandonAudioFocus() from *", 18, b"av focus", RV_FOCUS),
];

const FOCUS: [(S, u8); 5] = [
    (b"com.daudio.app.dipo.", 2),
    (b"com.google.android.projection.sink.", 1),
    (b"com.mnsoft.navi.", 3),
    (b"com.android.bluetooth.", 4),
    (b"com.daudio.app.radio.", 8),
];

const MEDIA_KEYS: [S; 16] = [
    b"src", b"raw_src", b"changed", b"active", b"state", b"has_pos", b"dur_ok", b"key_ms", b"kind", b"why", b"input", b"auto", b"keys", b"titles", b"dir",
    b"phone_titles",
];

// 클러스터 값 종류.
const HV_CONST: u8 = 0;
const HV_CALLER: u8 = 1;
const HV_ACCEPTED: u8 = 2;
const HV_MODE: u8 = 3;
const HV_OFF: u8 = 4;
const HV_CALL: u8 = 5;
const HV_ARTIST: u8 = 6;
const HV_FOLDER: u8 = 7;
const HV_LEN: u8 = 8;
const HV_TPMODE: u8 = 9;
const HV_TP: u8 = 10;

/// `hud_av_note`: (`TAG/LEVEL/BODY` 패턴, why, id, a, b, 값 종류).
const HUD: [(S, S, u8, i8, i16, u8); 31] = [
    (b"ClusterManager/D/ClusterManager.java(*)::onUpdateClusterWithArtistInfo - onUpdateClusterWithArtistInfo::mode = *, track = *, seconds = *, title = *, artist = *, isUserInput = *", b"caller", 0, -1, -1, HV_CALLER),
    (b"ClusterManager/D/ClusterManager.java(*)::onUpdateClusterInfo - onUpdateClusterInfo::mode = *, track = *, seconds = *, isUserInput = *", b"caller", 0, -1, -1, HV_CALLER),
    (b"ClusterService/D/updateClusterWithArtistInfo::mode = *,seconds = *, title = *, artist = *, user input = *", b"accepted", 2, -1, -1, HV_ACCEPTED),
    (b"ClusterService/D/updateClusterInfo::mode = *,seconds = *, title = *, user input = *", b"accepted", 2, -1, -1, HV_ACCEPTED),
    (b"ClusterService/E/updateClusterWithArtistInfo::mode = *, current mode = *", b"mode", 4, -1, -1, HV_MODE),
    (b"ClusterService/E/updateClusterInfo::mode = *, current mode = *", b"mode", 4, -1, -1, HV_MODE),
    (b"ClusterService/W/updateClusterWithArtistInfo()::mode = *, power off(*) or av off(*)", b"off", 5, -1, -1, HV_OFF),
    (b"ClusterService/W/updateClusterInfo()::mode = *, power off(*) or av off(*)", b"off", 5, -1, -1, HV_OFF),
    (b"ClusterService/D/updateClusterWithArtistInfo()::with HU_UserInput(0x01)", b"hu_bit", 6, 1, -1, HV_CONST),
    (b"ClusterService/D/updateClusterInfo()::with HU_UserInput(0x01)", b"hu_bit", 6, 1, -1, HV_CONST),
    (b"ClusterService/D/updateClusterWithArtistInfo::call status(*) / TMU call status(*)", b"call", 7, -1, -1, HV_CALL),
    (b"ClusterService/D/updateClusterInfo::call status(*) / TMU call status(*)", b"call", 7, -1, -1, HV_CALL),
    (b"ClusterService/[DIWE]/updateFileNameWithArtist::Parameters(*) are same as previous data.", b"tp_same", 27, 1, 1, HV_CONST),
    (b"ClusterService/[DIWE]/updateFileNameWithFolder::Parameters(*) are same as previous data.", b"tp_same", 27, 1, 1, HV_CONST),
    (b"ClusterService/[DIWE]/updateFilename::Parameters(*) are same as previous data.", b"tp_same", 27, 1, 2, HV_CONST),
    (b"ClusterService/[DIWE]/updateFilename::hasMusicStreamingSignals.. Parameters(*) are same as previous data.", b"tp_same", 27, 1, 2, HV_CONST),
    (b"ClusterService/[DIWE]/updateFileNameWithArtist::filename is *, length is *", b"tp_hud_begin", 28, -1, 202, HV_ARTIST),
    (b"ClusterService/[DIWE]/updateFileNameWithFolder::filename is *, length is *", b"tp_hud_begin", 28, -1, 203, HV_FOLDER),
    (b"ClusterService/[DIWE]/updateFilename::filename is *, length is *", b"tp_clu_begin", 34, -1, -1, HV_LEN),
    (b"ClusterService/[DIWE]/updateFileNameWithArtist::sendClearTP() will be called", b"tp_clear", 29, 1, 1, HV_CONST),
    (b"ClusterService/[DIWE]/updateFileNameWithFolder::sendClearTP() will be called", b"tp_clear", 29, 1, 1, HV_CONST),
    (b"ClusterService/[DIWE]/updateFilename::sendClearTP() will be called", b"tp_clear", 29, 1, 2, HV_CONST),
    (b"ClusterService/[DIWE]/*Ignore invalid TP Mode(*CurrentMode(*", b"tp_mode", 26, -1, -1, HV_TPMODE),
    (b"ClusterService/[DIWE]/*convertString is Zero!!!*", b"tp_zero", 30, 1, -1, HV_CONST),
    (b"ClusterService/[DIWE]/*PIO / OPIO model doesn't send TP / userInput.*", b"tp_reg", 31, 1, -1, HV_CONST),
    (b"ClusterService/[DIWE]/*isTPModeValidity*----> true*", b"tp_valid", 35, 1, -1, HV_CONST),
    (b"ClusterService/[DIWE]/*isTPModeValidity*----> false*", b"tp_invalid", 32, 0, -1, HV_CONST),
    (b"ClusterService/[DIWE]/*sendTPPacket::funcID(*", b"tp_err", 33, -2, -1, HV_TP),
    (b"ClusterService/[DIWE]/*sendILPacket::funcID(*", b"tp_err", 33, 6, -1, HV_CONST),
    (b"ClusterService/[DIWE]/*Cluster protocol is null.*", b"tp_err", 33, -3, -1, HV_CONST),
    (b"ClusterService/[DIWE]/*Micom is not initialized!!*", b"tp_err", 33, -4, -1, HV_CONST),
];

const TP_FUNCS: [(S, u8); 10] = [
    (b"TxHandleCon_H_UHUD_202)", 202),
    (b"TxHandleCon_H_UHUD_203)", 203),
    (b"HU_HFname_HUD_73)", 73),
    (b"TxHandleCon_H_UCLU_44)", 44),
    (b"TxHandleCon_H_UCLU_45)", 45),
    (b"TxHandleCon_H_UCLU_46)", 46),
    (b"TxHandleCon_H_UCLU_14)", 14),
    (b"TxHandleCon_H_UCLU_198)", 198),
    (b"TxHandleCon_H_UCLU_39)", 39),
    (b"TxHandleCon_H_UCLU_10)", 10),
];

/// 클러스터 원천 모드: (`::mode = ` 값, proto, 숨은 모드, id 가산).
const HUD_SRC: [(S, S, S, u8); 17] = [
    (b"DIPO", b"cp", b"", 0),
    (b"USB Audio", b"stock", b"49", 8),
    (b"BLUETOOTH STREAMING", b"stock", b"54", 14),
    (b"GPM", b"aa", b"", 20),
    (b"QQ MUSIC", b"stock", b"56", 36),
    (b"MUSIC STREAMING", b"stock", b"130", 42),
    (b"GENIE", b"stock", b"131", 48),
    (b"GENIE STREAMING", b"stock", b"131", 48),
    (b"GENIE MUSIC", b"stock", b"131", 48),
    (b"MELON", b"stock", b"132", 54),
    (b"MELON STREAMING", b"stock", b"132", 54),
    (b"MELON MUSIC", b"stock", b"132", 54),
    (b"FLO", b"stock", b"133", 60),
    (b"JIOSAAVN STREAMING", b"stock", b"133", 60),
    (b"VIBE", b"stock", b"134", 66),
    (b"VIBE STREAMING", b"stock", b"134", 66),
    (b"VIBE MUSIC", b"stock", b"134", 66),
];

// 이름 자르기 행 깃발.
const NC_OR: u8 = 1; // 실패하면 다음 행으로(`a || b`)
const NC_ALSO: u8 = 2; // 다음 행의 자르기도 이어서 한다(`a; b`)
const NC_NEVER: u8 = 4; // 조건으로는 고르지 않는다(ALSO 뒤칸)
const NC_PAIR: u8 = 8; // pair 방식
const NC_DHCP: u8 = 16; // DHCPACK 특수
const NC_COND: u8 = 32; // 조건 패턴이 따로 있다(없으면 `*lead*`)

/// `mask_names` 태그 묶음: (LINE 패턴, 묶음). 2는 BTCMService 특수.
const NAME_TAGS: [(S, u8); 9] = [
    (b"* BTCMStateMachine: *", 1),
    (b"* BTCMService: *", 2),
    (b"* LocalBluetoothManager: *", 3),
    (b"* AAProjection: *", 4),
    (b"* PhoneProjection: *", 5),
    (b"* CarPlay_: *", 6),
    (b"* TccCarPlay:*", 6),
    (b"* Iap2Service: *", 7),
    (b"* dnsmasq*", 8),
];

/// (묶음, 깃발, 조건 패턴, 앞 글, 뒤 글).
const NAME_T: [(u8, u8, S, S, S); 40] = [
    (1, NC_OR | NC_PAIR | NC_COND, b"*", b" to (", b", "),
    (1, NC_OR | NC_PAIR | NC_COND, b"*", b" disconnected (", b", "),
    (1, NC_OR | NC_PAIR | NC_COND, b"*", b"h/u (", b", "),
    (1, NC_PAIR | NC_COND, b"* (*, [0-9A-Fa-f][0-9A-Fa-f][:_-]*", b" (", b", "),
    (3, 0, b"", b"devName = ", b" address"),
    (3, NC_COND, b"*setConnectionFlag() :: * + *", b" + ", b""),
    (4, NC_COND, b"*onBTCMSpp*, device: * status: *", b", device: ", b" status: "),
    (4, NC_COND, b"*onBTCMSpp*, device: * length: *", b", device: ", b" length: "),
    (4, NC_COND, b"*onBTCMSpp*, device: *", b", device: ", b""),
    (4, 0, b"", b"UPDATE_DEVICE_NAME: ", b", isDeviceNameTrim"),
    (4, 0, b"", b"Update DeviceInfo, Name = ", b""),
    (4, 0, b"", b"deleted deviceName = ", b""),
    (4, NC_COND, b"*\\[AA >> PP] *, name: *", b", name: ", b""),
    (5, NC_ALSO, b"", b"connectedDeviceName = ", b", "),
    (5, NC_NEVER, b"", b"connectionDeviceName = ", b", "),
    (5, 0, b"", b"requestWLDeviceConnectStatusUpdate [", b"], connectStatus"),
    (5, 0, b"", b"requestWLDeviceConnectStatusUpdate: ", b""),
    (5, 0, b"", b"requestWLDeviceReadyStatusUpdate [", b"], Ready"),
    (5, NC_ALSO | NC_COND, b"@(*getWLDevName\\[*|*getConnectingDeviceName\\[*)", b"getWLDevName[", b"]"),
    (5, NC_NEVER, b"", b"getConnectingDeviceName[", b"]"),
    (5, 0, b"", b"getWLDevName = ", b", devInfo"),
    (5, NC_COND, b"*isFromBT\\[*], \\[*", b"], [", b"], trans["),
    (5, 0, b"", b"addDeviceStatusInfo (", b"), device"),
    (5, 0, b"", b"not exist DeviceStatusInfo: ", b""),
    (5, 0, b"", b"Update name[", b"], trans"),
    (5, 0, b"", b"DeviceStatusInfo name [", b"]"),
    (5, 0, b"", b"insertWLDevice, device = ", b""),
    (5, 0, b"", b"updateWLDevice, device: ", b", ret ="),
    (5, 0, b"", b"setConnectingDeviceName: ", b""),
    (5, 0, b"", b"showInitPopupBroadcast name: ", b", ppType"),
    (6, 0, b"", b"showConnectedOSD deviceName : ", b""),
    (6, 0, b"", b"mWiredDeviceName ", b""),
    (6, NC_COND, b"*AirPlay session started: [Ff]rom=*", b"rom=", b" D="),
    (6, 0, b"", b" name(", b") "),
    (6, NC_COND, b"*connecting to *.local.*", b"connecting to ", b".local."),
    (6, NC_COND, b"*resolved to: *.local.*", b"resolved to: ", b".local."),
    (7, 0, b"", b"mDeviceName ", b""),
    (7, 0, b"", b"send Device info name ", b""),
    (8, 0, b"", b"lease_set_hostname ", b", "),
    (8, NC_DHCP, b"", b"DHCPACK(", b""),
];

const DISP: [S; 4] = [b"cpuisync", b"aacompact", b"danpung-info-appear", b"danpung-appearance"];
const NAVK: [S; 9] = [
    b"*CarPlayService:*onSession*",
    b"*CarPlayService:*onAudioStream*",
    b"*CarPlay_:*DIPOALT*",
    b"*TccCarPlay:*Alt:*",
    b"*TccCarPlay:*Alt audio setting up *",
    b"*TccCarPlay:*ThreadPlayback()*",
    b"*TccCarPlay:*danpung-nav-audio v=1 *",
    b"*TccCarPlay:*danpung-nav-audio v=2 *",
    b"*TccCarPlay:*danpung-nav-audio v=3 *",
];
const RECK: [S; 5] = [b"DanpungPPOwner", b"DanpungMedia", b"BTCMService", b"CarPlay_:", b"MediaFocusControl"];
const CLUK: [S; 4] = [b" ClusterService:", b" ClusterManager:", b" ClusterManager ", b" ClusterService "];
const PRIV: [S; 11] = [
    b"title", b"artist", b"album", b"songinfo", b"mediainfo", b"metadata", b"musicinfo", b"splitscreenmusic", b"trackname", b"songname", b"musicname",
];
const SESSK: [S; 5] = [b"CarPlayService", b"ByeBye", b"ping timed out", b"onDisconnected", b"setGpmStatus"];
const SIGK: [S; 30] = [
    b"screen stream timeout",
    b"sender went dead.",
    b"keep alive",
    b"keep-alive",
    b"keepalive",
    b"idle timeout after ",
    b"teardown ",
    b"threadplayback()",
    b"pcm_write failed",
    b"audiostreameventwait()",
    b"alt: buffering complete,",
    b"startaudio : navisound - dipoalt",
    b"onaudiostreamstart()",
    b"onaudiostreamstop()",
    b"rtsp",
    b"socket",
    b"reset by peer",
    b"broken pipe",
    b"closing  connection",
    b"ap-sta-",
    b"ctrl-event-",
    b"ap-enabled",
    b"ap-disabled",
    b"disconnected due to excessive missing acks",
    b"disassociated due to inactivity",
    b"wifi_ap_state_changed",
    b"link down",
    b" has died",
    b"usbhostmanager",
    b"usbdevicemanager",
];
const ALT_LITERALS: [S; 4] = [b"CarPlay", b"cpuisync v=1 ", b"aacompact v=1 ", b"etNightMode"];
const ALT: [S; 14] = [
    b"* [VDIWEF] CarPlayService:*onAudioStream*streamType(101)*",
    b"* [VDIWEF] CarPlay_:*NaviSound - DIPOALT*",
    b"* [VDIWEF] TccCarPlay:*Alt audio setting up *",
    b"* [VDIWEF] TccCarPlay:*Alt: *",
    b"* [VDIWEF] TccCarPlay:*Stream Type(101)*",
    b"* [VDIWEF] TccCarPlay:*AudioStreamEventWait() : streamType(101)*",
    b"* [VDIWEF] TccCarPlay:*danpung-nav-audio v=*",
    b"* [VDIWEF] TccCarPlay:*Jitter Buffer Discard Excess*",
    b"* [VDIWEF] TccCarPlay: ### danpung-appearance *",
    b"* [VDIWEF] TccCarPlay: ### danpung-info-appear *",
    b"* I DanpungTheme: cpuisync v=1 *",
    b"* I DanpungLane: aacompact v=1 *",
    b"* [VDIWEF] *SetNightMode*",
    b"* [VDIWEF] *setNightMode*",
];
const SECRET: [S; 21] = [
    b"wifimacaddress",
    b"linkkey",
    b"link_key",
    b"link key",
    b"privatekey",
    b"private_key",
    b"private key",
    b"secret",
    b"-----begin",
    b"authtoken",
    b"auth_token",
    b"access_token",
    b"refresh_token",
    b"session_key",
    b"sessionkey",
    b"0x4301",
    b"cpc-airplay",
    b"danpung-theme.reply",
    b" pi=",
    b" pi:",
    b" pi ",
];
const SECRET_P: [S; 8] = [
    b"*imei[=: ]*",
    b"*imsi[=: ]*",
    b"*iccid[=: ]*",
    b"*meid[=: ]*",
    b"*msgtype[=: ]*17153*",
    b"*messageid[=: ]*17153*",
    b"*deviceid[=: ]*",
    b"*publickey[=: ]*",
];
const AM_KEEP: [S; 8] = [
    b"*: Start proc *",
    b"*: START u*",
    b"*: Process * has died*",
    b"*: Killing *",
    b"*: ANR in *",
    b"*: Force finishing *",
    b"*: Scheduling restart *",
    b"*: No longer want *",
];
const NAMEK: [S; 8] = [b" BTCM", b" LocalBluetoothManager: ", b" AAProjection: ", b" PhoneProjection: ", b" CarPlay_: ", b" TccCarPlay:", b" Iap2Service: ", b" dnsmasq"];
const RING_NAMES: [S; 14] = [
    b"detail.txt",
    b"detail.txt.1",
    b"detail.txt.2",
    b"detail.txt.3",
    b"detail.txt.4",
    b"detail.txt.5",
    b"detail.txt.6",
    b"detail.txt.7",
    b"detail.stats",
    b"detail.stats.tmp",
    b"detail.done",
    b"detail.done.tmp",
    b"sessions.txt",
    b"sessions.txt.1",
];
const FAM: [(S, &str, u8); 8] = [
    (b"cp end", "cp-end", 1),
    (b"aa end", "aa-end", 2),
    (b"cp audio", "audio", 3),
    (b"cp transport", "transport", 4),
    (b"wifi link", "wifi", 5),
    (b"wifi ap", "wifi", 5),
    (b"usb bus", "usb", 6),
    (b"proc exit", "proc", 7),
];

// ---------------------------------------------------------------- 파일

/// `DIR/name`.
#[inline(never)]
fn pj(dir: &Path, name: &[u8]) -> PathBuf {
    dir.join(OsStr::from_bytes(name))
}

/// `mv src dst`: 대상이 디렉터리면 셸 `mv`처럼 그 안으로 옮긴다.
#[inline(never)]
fn mv(src: &Path, dst: &Path) -> bool {
    let into;
    let to = if sh::is_dir(dst) {
        into = dst.join(src.file_name().unwrap_or_default());
        &into
    } else {
        dst
    };
    fs::rename(src, to).is_ok()
}

/// `print -r -- "$x" > tmp && mv tmp p`.
fn write_atomic(tmp: &Path, p: &Path, x: &[u8]) -> bool {
    sh::write_file(tmp, x, true) && mv(tmp, p)
}

/// `while IFS= read -r _row; do n++; [ n -lt cap ] || break; done < file`.
fn count_rows(p: &Path, cap: i32) -> i32 {
    let Ok(data) = fs::read(p) else { return 0 };
    (data.iter().filter(|&&c| c == b'\n').count() as i32).min(cap)
}

/// 배열 원소의 산술 값(없으면 0).
fn ari(arr: &[Option<Ctr>], i: usize) -> i32 {
    arr.get(i).and_then(|c| c.as_ref()).map_or(0, |c| c.v)
}

fn set_at(arr: &mut Vec<Option<Ctr>>, i: usize, v: Ctr) {
    if arr.len() <= i {
        arr.resize(i + 1, None);
    }
    if let Some(e) = arr.get_mut(i) {
        *e = Some(v);
    }
}

fn num_ctr(v: i32) -> Ctr {
    Ctr { v, raw: None }
}

impl DetailFilter {
    fn state(dir: &Path, faults: Option<PathBuf>, epoch: bool) -> Self {
        let zero = || Some(Ctr::default());
        Self {
            memory: None,
            projection: Box::new(super::BasicFilter::state(dir)),
            dir: dir.to_path_buf(),
            faults,
            ring: None,
            c: Default::default(),
            fl: vec![zero(); FILE_COUNT],
            fb: vec![zero(); FILE_COUNT],
            first: b"none".to_vec(),
            last: b"none".to_vec(),
            processed: b"none".to_vec(),
            epoch,
            gate: Gate::default(),
            replay: None,
            live_row: true,
            inc: false,
            reattach: None,
            sess_rows: 0,
            stamp: [0; 18],
            row: B::new(),
            hud_min: [0; 11],
            hud: [0; 128],
            rec_min: [0; 11],
            rec: [0; 128],
            sig: [[0; 11]; 96],
            pcm_next: 0,
            pcm_dirty: false,
            pcm_min: [0; 11],
            pcm: std::iter::repeat_with(Pcm::default).take(PCM_KEYS).collect(),
            thr: Default::default(),
            pid: [0; 8],
            bound: [-1; 8],
            frows: [-1; 8],
            fsec: None,
            nav: Nav::default(),
            nav_ret: B::new(),
            nav_tr: B::new(),
            tokens: BURST,
            iap: IAP_BURST,
            sec: None,
            sec_t: 0,
            alt: 0,
            tier0_counts: [0; 16],
            wireless_lines: 0,
            touch_ev_sec: 0,
            media_v3_min: [0; 11],
            media_v3_count: 0,
            need: false,
        }
    }

    pub(super) fn retrospective() -> Self {
        let mut f = Self::state(Path::new(""), None, false);
        f.projection = Box::new(super::BasicFilter::retrospective());
        f.memory = Some(Box::default());
        f.live_row = false;
        f
    }

    pub(super) fn into_rows(mut self) -> Option<Box<super::recent::More>> {
        if self.pcm_dirty { self.pcm_flush(); }
        let mut rows = self.memory?;
        rows.rate_dropped = self.c[RATE_DROPPED].v;
        Some(rows)
    }

    pub fn open(dir: &Path, start: &Start) -> Result<Self, i32> {
        let dirb = dir.as_os_str().as_bytes();
        let mut skip = before(&start.skip, b"|").to_vec();
        let mut inc = ew(&start.skip, b"|0");
        let floor = skip.clone();
        // FAULT_DIR: "$LL_SEG"/s[0-9]{6}이고 faults가 링크 아닌 디렉터리일 때만.
        let seg = sh::root("/data/nemesis/danpung-log/seg");
        let seg = seg.as_os_str().as_bytes();
        let mut faults = None;
        if dirb.len() == seg.len() + 8 && sw(dirb, seg) && sub(dirb, seg.len(), 2) == b"/s" && digits(sub(dirb, seg.len() + 2, 6)) {
            let f = sh::root("/data/nemesis/danpung-log/faults");
            if !sh::is_link(&f) && sh::is_dir(&f) {
                faults = Some(f);
            }
        }
        if !sw(dirb, b"/") || has(dirb, b"..") || dirb.contains(&b'\n') || !sh::is_dir(dir) || sh::is_link(dir) {
            return Err(64);
        }
        if RING_NAMES.iter().any(|n| sh::is_link(&pj(dir, n))) {
            return Err(64);
        }
        let _ = fs::remove_file(pj(dir, b"detail.done"));
        let mut f = Self::state(dir, faults, !start.epoch.is_empty());
        // 같은 세그먼트 재시작은 이어 간다.
        let stats = pj(dir, b"detail.stats");
        if sh::is_file(&stats) {
            f.restore(&stats);
            f.c[RESTARTS].inc();
            for s in [f.last.clone(), f.processed.clone()] {
                if s != b"none" && (skip.is_empty() || sh::stamp_before(&skip, &s)) {
                    skip = s;
                    inc = false;
                }
            }
        }
        f.inc = inc;
        if f.epoch {
            f.gate.token = start.epoch.clone();
            f.gate.second = start.epoch2.clone();
            f.gate.left = i32::from(start.markers);
            f.gate.floor = floor;
            f.gate.epoch_start();
        } else if sh::stamp_shape(&skip) {
            f.gate.s_floor_day = before(&skip, b" ").to_vec();
            f.gate.s_stamp = skip;
            f.gate.skip_arm_startup(&sh::wall_now());
        }
        if !f.open_ring() {
            return Err(74);
        }
        let sessions = pj(dir, b"sessions.txt");
        if sh::is_file(&sessions) {
            f.sess_rows = count_rows(&sessions, SESS_CAP);
        }
        if fs::metadata(pj(dir, b"detail.txt")).is_ok_and(|m| m.len() > 0) && ari(&f.fl, 0) == 0 {
            set_at(&mut f.fl, 0, num_ctr(1));
            f.rotate();
        }
        Ok(f)
    }

    /// `while IFS='=' read -r _key _value; do …; done < detail.stats`.
    fn restore(&mut self, path: &Path) {
        let Ok(mut data) = fs::read(path) else { return };
        data.retain(|&c| c != 0);
        let mut rest: &[u8] = &data;
        while let Some(i) = rest.iter().position(|&c| c == b'\n') {
            let line = rest.get(..i).unwrap_or_default();
            rest = rest.get(i + 1..).unwrap_or_default();
            let key = before(line, b"=");
            let mut value = line.get(key.len() + 1..).unwrap_or_default();
            // 마지막 변수: 남은 부분이 필드 하나와 끝 구분자뿐이면 그 구분자를 뗀다.
            if value.iter().filter(|&&c| c == b'=').count() == 1 && ew(value, b"=") {
                value = chop_end(value, b"=");
            }
            let arr = || value.split(ifs).filter(|w| !w.is_empty()).map(|w| Some(Ctr::word(w))).collect();
            match key {
                b"first_stamp" => self.first = value.to_vec(),
                b"last_stamp" => self.last = value.to_vec(),
                b"processed_stamp" => self.processed = value.to_vec(),
                b"file_lines" => self.fl = arr(),
                b"file_bytes" => self.fb = arr(),
                b"pcm_counts_v1" if wc(value) == PCM_KEYS => {
                    for (i, p) in self.pcm.iter_mut().enumerate() {
                        let n = wn(value, i);
                        if dig_le(n, 10) && !(n.len() > 1 && at(n, 0) == b'0') {
                            p.total = Ctr::word(n);
                        }
                    }
                }
                _ => {}
            }
            if digits(value) {
                if let Some(i) = NAMES.iter().position(|n| *n == key) {
                    if i != RECONNECT_DROPPED {
                        self.c[i] = Ctr::word(value);
                    }
                }
            }
        }
    }

    fn open_ring(&mut self) -> bool {
        self.ring = fs::OpenOptions::new().append(true).create(true).mode(0o666).open(pj(&self.dir, b"detail.txt")).ok();
        self.ring.is_some()
    }

    fn rotate(&mut self) -> bool {
        self.ring = None;
        let last = FILE_COUNT - 1;
        let (l, b) = (ari(&self.fl, last), ari(&self.fb, last));
        self.c[RING_LINES].add(l);
        self.c[RING_BYTES].add(b);
        self.c[ROTATIONS].inc();
        let _ = fs::remove_file(pj(&self.dir, RING_NAMES[last]));
        for i in (1..FILE_COUNT).rev() {
            let src = pj(&self.dir, RING_NAMES[i - 1]);
            if sh::exists(&src) {
                let dst = pj(&self.dir, RING_NAMES[i]);
                if mv(&src, &dst) && i == 1 {
                    export_cache::enqueue(&dst);
                }
            }
            for a in [&mut self.fl, &mut self.fb] {
                let v = a.get(i - 1).cloned().flatten().unwrap_or(Ctr { v: 0, raw: Some(B::new()) });
                set_at(a, i, v);
            }
        }
        set_at(&mut self.fl, 0, Ctr::default());
        set_at(&mut self.fb, 0, Ctr::default());
        self.open_ring()
    }

    // ------------------------------------------------------------ 통계 · 종료

    fn stats(&mut self, measure: bool) {
        let tmp = pj(&self.dir, b"detail.stats.tmp");
        if sh::is_link(&tmp) {
            return;
        }
        let mut ut: &[u8] = b"0";
        let mut st: &[u8] = b"0";
        let stat = sh::read_first_line(Path::new("/proc/self/stat")).unwrap_or_default();
        let rest = after_last(&stat, b") ");
        if wc(rest) >= 13 {
            ut = wn(rest, 11);
            st = wn(rest, 12);
        }
        if measure {
            let now = sh::wall_now();
            if now.len() >= 14 {
                let s = &self.stamp;
                let t = |x: &[u8], a| sh::sub_num(x, a, 2) * 3600 + sh::sub_num(x, a + 3, 2) * 60 + sh::sub_num(x, a + 6, 2);
                let mut lag = t(&now, 6) - t(s, 6);
                if lag < -60 {
                    lag += 86400;
                }
                if lag > self.c[MAX_LAG].v && lag <= 3600 {
                    self.c[MAX_LAG].v = lag;
                    self.c[MAX_LAG].raw = None;
                }
            }
        }
        let mut o = B::with_capacity(1024);
        o.extend_from_slice(b"version=1\n");
        for (i, &name) in NAMES.iter().enumerate().take(NCTR) {
            if i == BLANK {
                o.extend_from_slice(b"rate_limit=60/3000\niap2_rate_limit=30/1500\n");
            }
            if i == HUD_AV_DROPPED {
                o.extend_from_slice(b"pcm_counts_v1=");
                for (k, p) in self.pcm.iter().enumerate() {
                    if k > 0 {
                        o.push(b' ');
                    }
                    p.total.out(&mut o);
                }
                let nav: &[u8] = if self.nav.summary.is_empty() { b"-" } else { &self.nav.summary };
                push(&mut o, &[b"\nnavaudio=", nav, b"\n"]);
            }
            push(&mut o, &[name, b"="]);
            self.c[i].out(&mut o);
            o.push(b'\n');
        }
        push(
            &mut o,
            &[b"first_stamp=", &self.first, b"\nlast_stamp=", &self.last, b"\nprocessed_stamp=", &self.processed, b"\nfilter_utime=", ut, b"\nfilter_stime=", st],
        );
        for (k, a) in [(&b"\nfile_lines="[..], &self.fl), (b"\nfile_bytes=", &self.fb)] {
            o.extend_from_slice(k);
            for (n, c) in a.iter().flatten().enumerate() {
                if n > 0 {
                    o.push(b' ');
                }
                c.out(&mut o);
            }
        }
        o.extend_from_slice(b"\nfile_limit=8\nfile_byte_limit=2097152\nfile_line_limit=32768");
        write_atomic(&tmp, &pj(&self.dir, b"detail.stats"), &o);
    }

    // ------------------------------------------------------------ 세션 · 장애 기록

    /// `sess_put "$@"`: `pew` = `proto ev why`(정적), v = a b c w m 나머지.
    fn sess(&mut self, pew: &[u8], v: &[&[u8]]) -> bool {
        let p = before(pew, b" ");
        let r = after(pew, b" ");
        self.sess3(p, before(r, b" "), after(r, b" "), v)
    }

    #[inline(never)]
    fn sess3(&mut self, p: &[u8], e: &[u8], why: &[u8], v: &[&[u8]]) -> bool {
        let a = |i: usize| -> &[u8] { v.get(i).copied().unwrap_or_default() };
        let z = |i: usize| -> &[u8] {
            let x = a(i);
            if x.is_empty() {
                b"0"
            } else {
                x
            }
        };
        let mut row = std::mem::take(&mut self.row);
        // fault_put
        if let (Some(dir), Some(fam)) = (self.faults.as_ref().filter(|_| self.live_row).cloned(), FAM.iter().find(|f| before(f.0, b" ") == p && after(f.0, b" ") == e)) {
            row.clear();
            let seg = after_last(self.dir.as_os_str().as_bytes(), b"/");
            push(&mut row, &[&self.stamp, b" seg=", seg, b" proto=", p, b" ev=", e, b" why=", why, b" a=", z(0), b" b=", z(1), b" c=", z(2)]);
            if !a(3).is_empty() {
                push(&mut row, &[b" w=", a(3)]);
            }
            if !self.fault_append(&dir, fam.1, usize::from(fam.2), &row) || !self.fault_mark() {
                self.c[WRITE_FAILED].inc();
            }
        }
        let path = self.memory.is_none().then(|| pj(&self.dir, b"sessions.txt"));
        let mut ok = true;
        if let Some(path) = path.as_ref().filter(|_| self.sess_rows >= SESS_CAP) {
            ok = mv(path, &pj(&self.dir, b"sessions.txt.1"));
            if ok {
                self.sess_rows = 0;
            }
        }
        if ok {
            row.clear();
            push(&mut row, &[&self.stamp, b" sess v=1 proto=", p, b" ev=", e, b" why=", why, b" a=", z(0), b" b=", z(1), b" c=", z(2)]);
            for (k, i) in [(&b" m="[..], 4), (b" w=", 3), (b" ", 5)] {
                if !a(i).is_empty() {
                    push(&mut row, &[k, a(i)]);
                }
            }
            if let Some(mem) = &mut self.memory {
                mem.sessions.append(&row);
            } else {
                ok = path.is_some_and(|p| sh::append_line(&p, &row));
            }
        }
        self.row = row;
        if !ok {
            self.c[WRITE_FAILED].inc();
            return false;
        }
        self.c[SESS].inc();
        self.sess_rows += 1;
        true
    }

    /// `fault_put` 끝부분: 초가 바뀌면 `fault.mark`.
    fn fault_mark(&mut self) -> bool {
        let sec = arr::<14>(&self.stamp);
        if self.fsec != Some(sec) {
            let mark = pj(&self.dir, b"fault.mark");
            if sh::is_link(&mark) || !sh::write_file(&mark, &self.stamp, true) {
                return false;
            }
            self.fsec = Some(sec);
        }
        true
    }

    /// 기존 로거 `ll_fault_append`.
    fn fault_append(&mut self, dir: &Path, family: &str, id: usize, row: &[u8]) -> bool {
        let name = cat(&[b"fault-", family.as_bytes(), b".txt.1"]);
        let old = pj(dir, &name);
        let file = pj(dir, sub(&name, 0, name.len() - 2));
        if !sh::is_dir(dir) || sh::is_link(dir) || row.len() >= 128 || sh::is_link(&file) || sh::is_link(&old) {
            return false;
        }
        let mut n = self.frows.get(id).copied().unwrap_or(0);
        if n < 0 {
            n = if sh::is_file(&file) { count_rows(&file, 512) } else { 0 };
        }
        if n >= 512 {
            if !mv(&file, &old) {
                return false;
            }
            n = 0;
        }
        if !sh::append_line(&file, row) {
            return false;
        }
        if let Some(s) = self.frows.get_mut(id) {
            *s = n + 1;
        }
        true
    }

    fn minute(&self) -> [u8; 11] {
        arr(&self.stamp)
    }

    /// `signal_put`.
    fn signal_put(&mut self, id: usize, pew: &[u8], val: &[u8]) -> bool {
        let m = self.minute();
        if self.sig.get(id) == Some(&m) {
            self.c[SIGNAL_REPEATS].inc();
            return true;
        }
        if !self.sess(pew, &[val]) {
            return false;
        }
        if let Some(s) = self.sig.get_mut(id) {
            *s = m;
        }
        self.c[SIGNALS].inc();
        true
    }

    /// `reconnect_put`의 분당 상한: 쓸 수 있으면 true.
    fn rput(&mut self, id: usize) -> bool {
        let m = self.minute();
        if self.rec_min != m {
            self.rec_min = m;
            self.rec = [0; 128];
        }
        let Some(r) = self.rec.get_mut(id) else { return false };
        if *r >= 24 {
            self.c[RECONNECT_DROPPED].inc();
            return false;
        }
        *r += 1;
        true
    }

    // ------------------------------------------------------------ PCM

    /// `pcm_worker`: (slot, worker, type).
    fn pcm_worker(&mut self, key: &[u8], start: bool) -> (i32, B, i32) {
        let slashes = key.iter().filter(|&&c| c == b'/').count();
        if key.iter().any(|&c| !(c.is_ascii_digit() || c == b'/')) || sw(key, b"/") || ew(key, b"/") || slashes >= 2 {
            return (-1, b"-".to_vec(), -1);
        }
        let mut slot = self.thr.iter().position(|t| t.as_slice() == key).map_or(-1, |i| i as i32);
        if slot < 0 || start {
            if slot < 0 {
                slot = self.pcm_next.rem_euclid(8);
            }
            self.pcm_next = self.pcm_next.wrapping_add(1);
            let s = slot as usize & 7;
            self.thr[s] = key.to_vec();
            self.pid[s] = self.pcm_next;
            self.bound[s] = -1;
        }
        let s = slot as usize & 7;
        let mut w = B::new();
        self.c[RESTARTS].out(&mut w);
        push(&mut w, &[b".", nb(self.pid[s]).s()]);
        (slot, w, self.bound[s])
    }

    /// `pcm_flush`.
    fn pcm_flush(&mut self) {
        let saved = self.stamp;
        for id in 0..PCM_KEYS {
            let Some(p) = self.pcm.get_mut(id) else { continue };
            let Some(last) = p.last.take() else { continue };
            let (val, w, end, code, kind) = (std::mem::take(&mut p.val), std::mem::take(&mut p.w), std::mem::take(&mut p.end), p.code, p.kind);
            self.stamp = last;
            let pew = PCM_EV.get(usize::from(code)).map_or(&b""[..], |e| e.0);
            self.sess3(b"cp", b"pcm_sum", after_last(pew, b" "), &[&val, nb(kind).s(), &end, &w]);
        }
        self.stamp = saved;
        self.pcm_dirty = false;
    }

    /// `pcm_note`: 처리했으면 true(셸 `return 0`).
    fn pcm_note(&mut self, tag: &[u8], body0: &[u8], key: &[u8]) -> bool {
        let mut ty: i32 = 101;
        let mut val: B = b"-1".to_vec();
        let mut worker: B = b"-".to_vec();
        let mut event: Option<u8> = None;
        let code: u8;
        if tag == b"CarPlay_" || tag == b"CarPlayService" {
            if ew(body0, b"[ DipoService ] --< StartAudio : NaviSound - DIPOALT") {
                code = 0;
                val = b"1".to_vec();
            } else if ew(body0, b"[ DipoService ] --< StartAudio : NaviSound - DIPOALT failed") {
                code = 0;
                val = b"0".to_vec();
            } else {
                let start = sw(body0, b"[ CarPlayService ] onAudioStreamStart() : streamType(");
                if !start && !sw(body0, b"[ CarPlayService ] onAudioStreamStop() : streamType(") {
                    return false;
                }
                let Some(t) = sh::audio_callback_type(body0) else { return false };
                if start {
                    let (slot, _, pt) = self.pcm_worker(key, false);
                    if slot >= 0 {
                        let mut s = slot;
                        if pt != -1 && pt != t {
                            s = self.pcm_worker(key, true).0;
                        }
                        self.bound[s as usize & 7] = t;
                    }
                } else {
                    let pre = cat(&[before_last(key, b"/"), b"/"]);
                    for s in 0..8 {
                        if sw(&self.thr[s], &pre) && self.bound[s] == t {
                            self.bound[s] = -1;
                        }
                    }
                }
                return true;
            }
        } else if tag == b"TccCarPlay" {
            let body = sh::trim_start(body0);
            if gm(body, b"\\[AirPlay] Alt: Buffering complete, * ticks late") || gm(body, b"Alt: Buffering complete, * ticks late") {
                let b = chop(body, b"[AirPlay] ");
                let mut raw = chop(b, b"Alt: Buffering complete, ");
                let ms = before(raw, b" ");
                raw = after(raw, b" ms (");
                let frames = before(raw, b")");
                raw = chop_end(after(raw, b"), "), b" ticks late");
                if !dig_le(ms, 5) || !dig_le(frames, 9) || b != cat(&[b"Alt: Buffering complete, ", ms, b" ms (", frames, b"), ", raw, b" ticks late"]) {
                    return false;
                }
                let word = if matches!(at(raw, 0), b'+' | b'-') { sub(raw, 1, usize::MAX) } else { raw };
                if !dig_le(word, 20) {
                    return false;
                }
                let v = strip0(word);
                let v: &[u8] = if v.is_empty() { b"0" } else { v };
                if v.len() == 20 && v > &b"18446744073709551615"[..] {
                    return false;
                }
                val = if sw(raw, b"-") && v != b"0" { cat(&[b"-", v]) } else { v.to_vec() };
                code = 1;
            } else {
                let body = chop(body, b"[TccCarPlayAudioTinyALSA] ");
                if gm(body, b"TccCarPlayAudioTinyALSA_ThreadPlayback() Start : Stream Type(*) channels(*")
                    || gm(body, b"TccCarPlayAudioTinyALSA_ThreadPlayback() Stop : Stream Type(*)")
                {
                    let t = before(after(body, b"Stream Type("), b")");
                    ty = if matches!(t, b"100" | b"101" | b"102") { sh::num(t) } else { -1 };
                    let start = has(body, b" Start : ");
                    let (slot, w, _) = self.pcm_worker(key, start);
                    if slot >= 0 {
                        let s = slot as usize & 7;
                        if start {
                            self.bound[s] = ty;
                        } else {
                            self.thr[s].clear();
                        }
                    }
                    code = if start { 2 } else { 3 };
                    worker = w;
                    val = b"0".to_vec();
                } else if gm(body, b"AudioStreamEventWait() : streamType(*) * usec with */0x*") {
                    let t = before(after(body, b"streamType("), b")");
                    ty = if matches!(t, b"100" | b"101" | b"102") { sh::num(t) } else { -1 };
                    let tail = sh::trim_end(after(body, b" usec with "));
                    let word = after_last(tail, b"/0x");
                    if word.is_empty() || word.len() > 8 || !word.iter().all(|&c| hexc(c)) {
                        return false;
                    }
                    let frames = strip0(word);
                    let raw = before(tail, b"/");
                    if tail != cat(&[raw, b"/0x", word]) {
                        return false;
                    }
                    let neg = sw(raw, b"-");
                    let w2 = if matches!(at(raw, 0), b'+' | b'-') { sub(raw, 1, usize::MAX) } else { raw };
                    if !dig_le(w2, 10) {
                        return false;
                    }
                    let v = strip0(w2);
                    if v.is_empty() {
                        if !frames.is_empty() || neg {
                            return false;
                        }
                        if ty != 101 {
                            return true;
                        }
                        let ms = before(after(after(body, b"streamType("), b") "), b" usec with ");
                        if !dig_le(ms, 9) {
                            return false;
                        }
                        let m = strip0(ms);
                        val = if m.is_empty() { b"0".to_vec() } else { m.to_vec() };
                        code = 4;
                    } else {
                        if frames.is_empty() || (v.len() == 10 && v > (if neg { &b"2147483648"[..] } else { b"2147483647" })) {
                            return false;
                        }
                        val = if neg { cat(&[b"-", v]) } else { v.to_vec() };
                        code = 5;
                    }
                } else if sw(body, b"TccCarPlayAudioTinyALSA_ThreadPlayback() : ") || gm(body, b"pcm_write failed retry(*)") {
                    let b = chop(body, b"TccCarPlayAudioTinyALSA_ThreadPlayback() : ");
                    if gm(b, b"pcm_write failed retry(*)") {
                        code = 8;
                        let r = chop_end(after(b, b"retry("), b")");
                        let e = match r {
                            b"0" => 7,
                            b"1" => 8,
                            _ => 9,
                        };
                        event = Some(e);
                        if e != 9 {
                            val = r.to_vec();
                        }
                    } else if gm(b, b"retry pcm_open(*)... count(*)") || b == b"pcm_open retry" {
                        code = 6;
                        if gm(b, b"*count(*)") {
                            let r = chop_end(after_last(b, b"count("), b")");
                            if r.len() == 1 && digits(r) {
                                val = r.to_vec();
                            }
                        }
                    } else if sw(b, b"pcm device open fail(") || sw(b, b"pcm device open failed(") {
                        code = 7;
                    } else {
                        return false;
                    }
                    let (_, w, pt) = self.pcm_worker(key, false);
                    ty = pt;
                    worker = w;
                } else {
                    return false;
                }
            }
        } else {
            return false;
        }
        let Some(&(pew, ev0)) = PCM_EV.get(usize::from(code)) else { return true };
        let ev = event.unwrap_or(ev0);
        let slot = if (100..=102).contains(&ty) { ty - 99 } else { 0 };
        let id = if code == 4 { 1 } else { (slot * 10 + i32::from(ev)) as usize };
        let m = self.minute();
        let Some(p) = self.pcm.get_mut(id) else { return true };
        if p.total.v < 2_147_483_647 {
            p.total.inc();
        }
        if p.seen != m {
            p.seen = m;
            p.samples = 0;
        }
        let tyb = nb(ty);
        if p.samples == 0 || (p.samples < 20 && (code < 5 || worker != p.prev)) {
            let mut total = B::new();
            p.total.out(&mut total);
            if !self.sess(pew, &[&val, tyb.s(), &total, &worker]) {
                return true;
            }
            if let Some(p) = self.pcm.get_mut(id) {
                p.samples += 1;
                p.prev = worker;
            }
            self.c[SIGNALS].inc();
        } else {
            p.last = Some(self.stamp);
            p.val = val;
            p.code = code;
            p.kind = ty;
            p.w = worker;
            p.end.clear();
            let t = p.total.clone();
            t.out(&mut p.end);
            self.pcm_dirty = true;
            self.c[SIGNAL_REPEATS].inc();
        }
        self.pcm_min = m;
        true
    }

    // ------------------------------------------------------------ 신호 · 재연결 · 미디어 · 클러스터

    /// `signal_note`.
    fn signal_note(&mut self, line: &[u8]) {
        let tail = sub(line, 19, usize::MAX);
        let tag = tag_of(tail);
        let body = after(line, b": ");
        let key = cat(&[wn(tail, 0), b"/", wn(tail, 1)]);
        if self.pcm_note(tag, body, &key) {
            return;
        }
        if let Some((ev, v)) = sh::cp_link_event(tag, body) {
            if let Some(&(id, pew)) = CPL.get(ev as usize).filter(|c| c.0 != 0) {
                let n = nb(v);
                self.signal_put(usize::from(id), pew, if ev == 10 { n.s() } else { b"" });
                return;
            }
        }
        let Some(&(_, group)) = SIG_TAGS.iter().find(|t| t.0 == tag) else { return };
        let l;
        let b: &[u8] = if group == 1 {
            l = lower(body);
            &l
        } else {
            body
        };
        let Some(&(_, _, id, pew)) = SIG.iter().find(|r| r.0 == group && gm(b, r.1)) else { return };
        if group == 5 {
            let v = before(chop(body, b"Process "), b" ");
            if let Some(code) = PROCS.iter().position(|p| *p == v) {
                let c = nb(code as i32 + 1);
                self.signal_put(15 + code, pew, c.s());
            }
            return;
        }
        self.signal_put(usize::from(id), pew, b"");
    }

    /// `reconnect_note`.
    fn reconnect_note(&mut self, tag: &[u8], body: &[u8]) {
        let j = cat(&[tag, b"/", body]);
        let Some(&(_, id, pew, kind)) = REC.iter().find(|r| gm(&j, r.0)) else { return };
        let id = usize::from(id);
        let mut why: &[u8] = after_last(pew, b" ");
        let mut pe: &[u8] = before_last(pew, b" ");
        let mut v: &[u8] = b"";
        let num;
        match kind {
            RV_MEDIA2 => return self.media_note(body),
            RV_MEDIA1 => {
                let src: &[u8] = if wn(body, 2) == b"src=1" { b"aa" } else { b"cp" };
                let code = chop(wn(body, 3), b"kind=");
                let base = if src == b"cp" { 24 } else { 20 };
                if self.rput(base + usize::from(at(code, 0).wrapping_sub(b'0'))) {
                    self.sess3(src, b"media_input", b"classified", &[code, chop(wn(body, 4), b"input="), chop(wn(body, 5), b"auto=")]);
                }
                return;
            }
            RV_MODE => {
                v = after_last(body, b"mode=");
                if !matches!(v, b"-1" | b"2" | b"3" | b"4" | b"49" | b"54" | b"96" | b"115" | b"116") {
                    return;
                }
            }
            RV_MAIN => v = after_last(body, b" main="),
            RV_BT => {
                pe = pew;
                why = if has(body, b" HFP-") { b"hfp" } else { b"a2dp" };
                v = before(after_last(body, b", N: "), b", P:");
                if !matches!(v, [b'0'..=b'3']) {
                    return;
                }
            }
            RV_SCREEN => {
                v = match before(after(body, b"Screen: "), b" ") {
                    b"ENABLE" => b"1",
                    b"DISABLE" => b"0",
                    b"SAME" => b"2",
                    _ => return,
                };
            }
            RV_HELD => {
                v = match after_last(body, b" ") {
                    b"true" => b"1",
                    b"false" => b"0",
                    _ => return,
                };
            }
            RV_FOCUS => {
                pe = pew;
                why = if has(body, b" requestAudioFocus() from ") { b"request" } else { b"abandon" };
                let r = after(body, b"AudioFocus() from ");
                num = nb(FOCUS.iter().find(|f| has(r, f.0)).map_or(7, |f| i32::from(f.1)));
                v = num.s();
            }
            _ => {}
        }
        if self.rput(id) {
            self.sess3(before(pe, b" "), after(pe, b" "), why, &[v]);
        }
    }

    /// `media_note`.
    fn media_note(&mut self, body: &[u8]) {
        let n = wc(body);
        if body.len() > 224 || (n != 16 && n != 18) {
            return;
        }
        let (mut src, mut kind, mut why, mut input, mut auto) =
            (&b""[..], &b""[..], &b""[..], &b""[..], &b""[..]);
        let mut fields = B::new();
        for (i, k) in MEDIA_KEYS.iter().take(n - 2).enumerate() {
            let word = wn(body, i + 2);
            let Some(v) = word.strip_prefix(*k).and_then(|r| r.strip_prefix(b"=")) else { return };
            let bit = matches!(v, [b'0'..=b'1']);
            let ok = match i {
                0 => {
                    src = match v {
                        b"1" => b"aa",
                        b"2" => b"cp",
                        _ => return,
                    };
                    true
                }
                1 => v == b"-1" || matches!(v, [b'0'..=b'2']),
                4 => v == b"-1" || matches!(v, [b'0'..=b'4']),
                2 | 3 | 5 | 6 => bit,
                10 => {
                    input = v;
                    bit
                }
                11 => {
                    auto = v;
                    bit
                }
                8 => {
                    kind = v;
                    matches!(v, [b'0'..=b'4'])
                }
                9 => {
                    why = v;
                    matches!(v, [b'0'..=b'9'] | [b'1', b'0'..=b'8'])
                }
                14 => matches!(v, [b'0'..=b'2']),
                _ => (i == 7 && v == b"-1") || (dig_le(v, if i == 7 { 5 } else { 6 }) && !(v.len() > 1 && at(v, 0) == b'0')),
            };
            if !ok {
                return;
            }
            if !fields.is_empty() {
                fields.push(b' ');
            }
            fields.extend_from_slice(word);
        }
        let mut id = 32 + sh::num(why) as usize;
        if src != b"cp" {
            id += 20;
        }
        if self.rput(id) {
            self.sess3(src, b"media_input", b"decision", &[kind, input, auto, b"", b"", &fields]);
        }
    }

    /// `hud_av_note`.
    fn hud_av_note(&mut self, tag: &[u8], level: &[u8], body: &[u8], worker: &[u8]) {
        let j = cat(&[tag, b"/", level, b"/", body]);
        let Some(&(_, why, id0, a0, b0, kind)) = HUD.iter().find(|r| gm(&j, r.0)) else { return };
        let (mut id, mut a, mut b, mut c) = (usize::from(id0), i32::from(a0), i32::from(b0), -1);
        let len_after = |s: &[u8], k: &[u8]| hud_av_len(after_last(s, k));
        let pair = |k: &[u8], post_key: &[u8], c: &mut i32| -> i32 {
            let pre = before_last(body, k);
            let post = after_last(body, k);
            if has(post, post_key) {
                *c = len_after(post, post_key);
            }
            if has(pre, b", length is ") {
                len_after(pre, b", length is ")
            } else {
                -1
            }
        };
        let mut flag: &[u8] = b"";
        match kind {
            HV_CALLER | HV_ACCEPTED => {
                flag = if kind == HV_CALLER { after_last(body, b", isUserInput = ") } else { after_last(body, b", user input = ") };
            }
            HV_MODE => b = hud_av_mode(after(body, b", current mode = ")),
            HV_OFF | HV_CALL => {
                let (k, x): (&[u8], &[u8]) = if kind == HV_OFF { (b", power off(", b") or av off(") } else { (b"::call status(", b") / TMU call status(") };
                let Some(t) = tri(after(body, k), x) else { return };
                (b, c) = t;
            }
            HV_ARTIST => {
                a = if has(body, b",  artistName is ") {
                    pair(b",  artistName is ", b", length is ", &mut c)
                } else if has(body, b", artist is ") {
                    pair(b", artist is ", b", artistLength is ", &mut c)
                } else {
                    len_after(body, b", length is ")
                };
            }
            HV_FOLDER => {
                a = if has(body, b",  folder is ") { pair(b",  folder is ", b", length is ", &mut c) } else { len_after(body, b", length is ") };
            }
            HV_LEN => a = len_after(body, b", length is "),
            HV_TPMODE => {
                let tail = after(body, b"Ignore invalid TP Mode(");
                let x = before(tail, b"CurrentMode(");
                a = hud_av_mode(sub(x, 0, x.iter().position(|c| b".),".contains(c)).unwrap_or(x.len())));
                b = hud_av_mode(before(after(tail, b"CurrentMode("), b")"));
            }
            HV_TP => {
                if let Some(f) = TP_FUNCS.iter().find(|f| has(body, &cat(&[b"sendTPPacket::funcID(TP_", f.0]))) {
                    a = i32::from(f.1);
                }
            }
            _ => {}
        }
        let mut proto: &[u8] = b"av";
        let mut mode: &[u8] = b"";
        if kind <= HV_OFF && kind != HV_CONST {
            let src = before(after(body, b"::mode = "), b",");
            let Some(s) = HUD_SRC.iter().find(|s| s.0 == src) else { return };
            proto = s.1;
            mode = s.2;
            id += usize::from(s.3);
        }
        if kind == HV_CALLER || kind == HV_ACCEPTED {
            match flag {
                b"true" => {
                    a = 1;
                    id += 1;
                }
                b"false" => a = 0,
                _ => return,
            }
        }
        let cap = if (kind == HV_CALLER || kind == HV_ACCEPTED) && a == 0 {
            12
        } else if why == b"tp_valid" {
            120
        } else {
            60
        };
        let m = self.minute();
        if self.hud_min != m {
            self.hud_min = m;
            self.hud = [0; 128];
        }
        let Some(cnt) = self.hud.get_mut(id) else { return };
        if *cnt >= cap {
            self.c[HUD_AV_DROPPED].inc();
            return;
        }
        *cnt += 1;
        self.sess3(proto, b"hud_av", why, &[nb(a).s(), nb(b).s(), nb(c).s(), worker, mode]);
    }

    /// `sess_note`: 세션 줄이면 true.
    fn sess_note(&mut self, l: &[u8]) -> bool {
        let tail = sub(l, 19, usize::MAX);
        if !matches!(tag_of(tail), b"CarPlayService" | b"CarPlay_" | b"AAProjection" | b"GalReceiver" | b"PhoneProjection") {
            return false;
        }
        const RESET: [S; 2] = [b"*\\[ CarPlayService ] onSessionCreated()*", b"*\\[ CarPlayService ] onSessionStarted()*"];
        const END: [S; 2] = [b"*\\[ CarPlayService ] onSessionFailed()*", b"*\\[ CarPlayService ] onSessionFinalized()*"];
        if first_gm(l, &RESET).is_some() || (first_gm(l, &END).is_some() && self.nav_end_matches(&cat(&[wn(tail, 0), b"/", wn(tail, 1)]), after(l, b": "))) {
            self.thr = Default::default();
        }
        let Some(&(_, pew, key, stop, b)) = SESS_T.iter().find(|r| gm(l, r.0)) else { return false };
        let v: B = if key.is_empty() {
            B::new()
        } else if let Some(k) = key.strip_prefix(b"=") {
            k.to_vec()
        } else {
            let x = after_last(l, key);
            sess_number(if stop.is_empty() { x } else { before(x, stop) })
        };
        if pew == b"aa end disconnect" {
            let b: &[u8] = if has(l, b" retry=true ") { b"1" } else { b"0" };
            let c: &[u8] = if has(l, b" session=USB") {
                b"1"
            } else if has(l, b" session=Wireless") {
                b"2"
            } else {
                b"0"
            };
            self.sess(pew, &[&v, b, c]);
        } else {
            self.sess(pew, &[&v, b]);
        }
        true
    }

    /// 기존 로거 `ll_nav_end_matches`(셸 전역 NAV_* 미러).
    fn nav_end_matches(&self, sender: &[u8], body: &[u8]) -> bool {
        let cur = &self.nav.sender;
        if cur.is_empty() {
            return true;
        }
        if before_last(sender, b"/") != before_last(cur, b"/") || (sender == self.nav_ret.as_slice() && sender != cur.as_slice()) {
            return false;
        }
        !gm(body, b"*transportType([01])") || after_last(body, b"transportType(") == self.nav_tr.as_slice()
    }

    // ------------------------------------------------------------ 이름 · 마스킹

}
#[derive(Default)]
struct Masker { hits: i32, nhits: i32 }
impl Masker {
    fn name_cut(&mut self, line: &mut B, lead: &[u8], tail: &[u8], pair: bool) -> bool {
        if !has(line, lead) {
            return false;
        }
        let a = after(line, lead);
        let n = if pair {
            before_last(before(a, b")"), tail)
        } else if tail.is_empty() {
            a
        } else {
            before(a, tail)
        };
        if matches!(n, b"" | b"null" | b"<NAME>") {
            return false;
        }
        let keep = line.len() - a.len();
        let new = cat(&[sub(line, 0, keep), b"<NAME>", a.get(n.len()..).unwrap_or_default()]);
        *line = new;
        self.nhits += 1;
        true
    }

    /// 끝 `a`를 `<NAME>`+뒤로 바꾼다(`LINE=${LINE:0:len-len(a)}<NAME>…`).
    fn name_tail(&mut self, line: &mut B, a_len: usize, tail: &[u8]) {
        line.truncate(line.len() - a_len);
        push(line, &[b"<NAME>", tail]);
        self.nhits += 1;
    }

    /// `mask_btcm_service`: false면 줄 전체를 보류한다.
    fn mask_btcm_service(&mut self, line: &mut B) -> bool {
        let l = lower(line);
        if has(&l, b"removefactorydevice") || has(&l, b"device name") {
            let mut msg = sh::trim_start(after(line, b" BTCMService: "));
            for p in [&b"<>"[..], b"<BTCM>", b"[BTCM]"] {
                if sw(msg, p) {
                    msg = chop(msg, p);
                    break;
                }
            }
            let msg = sh::trim_start(msg);
            if !gm(msg, b"removeFactoryDevice*device name is *") {
                return false;
            }
            if before(chop(msg, b"removeFactoryDevice"), b"device name is ").iter().any(|c| !b" \t:,()-".contains(c)) {
                return false;
            }
            let a = after(line, b"device name is ");
            if !matches!(a, b"" | b"null" | b"<NAME>") {
                let n = a.len();
                self.name_tail(line, n, b"");
            }
            return true;
        }
        if has(line, b"; (") {
            let a = after(line, b"; (");
            let n = a.len();
            if ew(a, b")") {
                if !matches!(chop_end(a, b")"), b"" | b"null" | b"<NAME>") {
                    self.name_tail(line, n, b")");
                }
            } else if !matches!(a, b"" | b"null" | b"<NAME>") {
                self.name_tail(line, n, b"");
            }
        }
        true
    }

    /// `mask_names`: false면 줄 전체를 보류한다.
    fn mask_names(&mut self, line: &mut B) -> bool {
        let Some(&(_, group)) = NAME_TAGS.iter().find(|t| gm(line, t.0)) else { return true };
        if group == 2 {
            return self.mask_btcm_service(line);
        }
        let mut i = 0;
        while let Some(&(g, fl, cond, lead, tail)) = NAME_T.get(i) {
            i += 1;
            let hit = g == group && fl & NC_NEVER == 0 && if fl & NC_COND != 0 { gm(line, cond) } else { has(line, lead) };
            if !hit {
                continue;
            }
            if fl & NC_DHCP != 0 {
                let d = after(line, b"DHCPACK(");
                if wc(d) >= 4 {
                    let new = cat(&[before(line, b"DHCPACK("), b"DHCPACK(", wn(d, 0), b" ", wn(d, 1), b" ", wn(d, 2), b" <NAME>"]);
                    *line = new;
                    self.nhits += 1;
                }
                break;
            }
            let ok = self.name_cut(line, lead, tail, fl & NC_PAIR != 0);
            if fl & NC_ALSO != 0 {
                if let Some(&(_, _, _, l2, t2)) = NAME_T.get(i) {
                    self.name_cut(line, l2, t2, false);
                }
            }
            if fl & NC_OR == 0 || ok {
                break;
            }
        }
        true
    }

    /// All masks use the legacy priority and longest-match functions.
    fn mask_line(&mut self, line: &mut B) -> bool {
        self.mask_line_impl(line, false)
    }

    fn mask_line_impl(&mut self, line: &mut B, fast: bool) -> bool {
        let mut out = B::new();
        let mut next = false;
        let mut offset = 0;
        self.hits = 0;
        for w0 in line.split(ifs) {
            let start = offset;
            offset += w0.len() + 1;
            if w0.is_empty() {
                continue;
            }
            let previous_hits = self.hits;
            let mut w = Cow::Borrowed(w0);
            let mut candidates = mask_candidates(w0, fast);
            if w0.len() > 64 {
                if next || candidates & ALL_MASK_PATTERNS != 0
                    && (any_id(w0, &IDS[..8]) || any_at(w0, serial_sep_at))
                {
                    w = Cow::Borrowed(b"<MASKED>");
                    self.hits += 1;
                }
                next = false;
            } else {
                for (k, &(det, m, r)) in REPL.iter().enumerate() {
                    if k == 3 && candidates & MASK_NAME != 0 && any_at(&w, star3_at) {
                        if let Some(v) = star_name(&w) {
                            w = Cow::Owned(v);
                            self.hits += 1;
                            candidates = mask_candidates(&w, fast);
                        }
                    }
                    if candidates & (1 << k) != 0 && any_at(&w, det) {
                        w = Cow::Owned(rep(&w, r, m));
                        self.hits += 1;
                        candidates = mask_candidates(&w, fast);
                    }
                }
                if next {
                    if w.as_ref() != b"=" && w.as_ref() != b":" {
                        next = false;
                        if let Some(v) = mask_value(&w) {
                            w = Cow::Owned(v);
                            self.hits += 1;
                        }
                    }
                } else if candidates & MASK_SERIAL != 0 && any_at(&w, serial_at) {
                    let l = lower(&w);
                    let mut k: &[u8] = &l;
                    if matches!(k.last(), Some(b':' | b'=')) {
                        k = sub(k, 0, k.len() - 1);
                    }
                    if matches!(k.last(), Some(b']' | b'"' | b'\'')) {
                        k = sub(k, 0, k.len() - 1);
                    }
                    const KEYS: [S; 5] = [b"serial", b"serialno", b"serial_no", b"serialnumber", b"serial_number"];
                    if KEYS.iter().any(|s| ew(k, s)) {
                        next = true;
                    } else if serial_key(k, false).is_some() {
                        if let Some(p) = serial_key(&l, true) {
                            if let Some(v) = mask_value(sub(&w, p + 1, usize::MAX)) {
                                let row = w.to_mut();
                                row.truncate(p + 1);
                                row.extend_from_slice(&v);
                                self.hits += 1;
                            }
                        }
                    }
                }
            }
            if self.hits != 0 {
                if previous_hits == 0 {
                    // Preserve original spacing unless a replacement requires
                    // the legacy join. Only then copy the untouched prefix.
                    out.reserve(line.len() + 16);
                    for prefix in line[..start].split(ifs).filter(|w| !w.is_empty()) {
                        append_mask_word(&mut out, prefix);
                    }
                }
                append_mask_word(&mut out, &w);
            }
        }
        if self.hits != 0 {
            *line = out;
        }
        if fast {
            !line.split(ifs).any(|w| mask_candidates(w, true) & 0x7f != 0 && any_id(w, &RESID))
        } else {
            !any_id(line, &RESID)
        }
    }
}
impl DetailFilter {
    fn withhold(&mut self, line: &mut B, suffix: &[u8]) {
        let new = cat(&[before(line, b": "), b": <WITHHELD>", suffix]);
        *line = new;
        self.c[WITHHELD].inc();
    }

    // ------------------------------------------------------------ 본 루프 한 바퀴

    fn body(&mut self, raw: &[u8], ring: Option<usize>) -> Option<B> {
        self.c[INPUT].inc();
        if self.c[INPUT].v & 255 == 0 {
            self.need = true;
        }
        if !(raw.len() >= 19 && sh::stamp_shape(sub(raw, 0, 18)) && at(raw, 18) == b' ') {
            self.c[SHAPE].inc();
            return None;
        }
        self.stamp = arr(raw);
        let day = sub(raw, 0, 5);
        let r = if let Some(r) = ring {
            let (admission, live) = self.gate.direct(raw, &self.stamp, r, self.replay.as_mut().map(|g| &mut g[r]), self.inc);
            self.live_row = live;
            admission
        } else if self.epoch {
            self.gate.epoch_live(raw, &self.stamp)
        } else if has(raw, b" DanpungLogEpoch: ") {
            return None;
        } else if self.gate.s_floor_day.is_empty() {
            0
        } else {
            let st = self.stamp;
            self.gate.skip_live(&st, day, self.inc)
        };
        match r {
            0 => {}
            2 => return Some(day.to_vec()),
            _ => {
                self.c[SKIPPED].inc();
                return None;
            }
        }
        if self.need && self.memory.is_none() {
            self.need = false;
            self.stats(true);
        }
        self.processed = self.stamp.to_vec();
        let mut line = raw.to_vec();
        let head = before(&line, b": ");
        let tag = wn(head, 5);
        let msg = after(&line, b": ");
        if tag == b"dalvikvm" {
            let (scope, problem) = dalvik_diagnostic(msg)?;
            if wc(head) == 6 && dig_le(wn(head, 2), 7) && dig_le(wn(head, 3), 7)
                && matches!(wn(head, 4), b"V" | b"D" | b"I" | b"W" | b"E" | b"F") {
                // The raw VM message can contain paths and class-loader arguments.
                self.store_row(cat(&[&self.stamp, b" ", wn(head, 2), b" ", wn(head, 3),
                    b" ", wn(head, 4), b" dalvikvm: ", problem, b" scope=", scope]));
            }
            return None;
        }
        let wireless = matches!(tag, b"hostapd" | b"wpa_supplicant");
        let wireless_key_event = wireless && (matches!(wn(head, 4), b"E" | b"F")
            || sh::cp_link_event(tag, msg).is_some() || has(msg, b"AP-ENABLED"));
        let iap2 = tag == b"iAP2";
        let iap2_blank = iap2 && msg.iter().all(|c| b" \t-".contains(c));
        let high_signal = high_signal(tag, msg);
        if (tag.starts_with(b"HfDeviceBTCMSppApi") && (has(msg, b"connectedAddress") || msg.starts_with(b"Valid byte:")))
            || has(msg, b"iAP2LinkActionHandleData")
            || has(msg, b"< Dump ") || any_at(raw, dump_at) || any_at(msg, d8_at) {
            self.c[DUMPS].inc();
            return None;
        }
        let media_v2 = tag == b"DanpungMedia" && super::records::media_v2_bytes(msg);
        let diagnostic = if media_v2 {
            Some(msg.to_vec())
        } else {
            sh::numeric_diagnostic_any_tag(tag, msg)
        };
        let typed = sh::mirrored_diagnostic(tag) || sh::mirrored_diagnostic(msg) || has(msg, b"danpung-cpc-admit ")
            || [b" src=aa ".as_slice(), b" src=cp ", b" src=stocknavi "]
                .iter()
                .any(|k| has(msg, k) && sh::mirrored_diagnostic(after(msg, k)))
            || [b"src=aa ".as_slice(), b"src=cp ", b"src=stocknavi "]
                .iter()
                .any(|k| msg.strip_prefix(*k).is_some_and(sh::mirrored_diagnostic));
        let valid_numeric = diagnostic.is_some();
        let mut display = false;
        let mut scrubbed_probe = false;
        if let Some(row) = diagnostic {
            if row.starts_with(b"aacompact v=1 ") && !legacy_compact_source(head) {
                self.c[SHAPE].inc();
                return None;
            }
            let clean_head = if typed_probe_header_clean(head) {
                head.to_vec()
            } else {
                let (h, hit) = scrub_probe_prefix(head);
                if hit {
                    self.c[MASKED].inc();
                }
                h
            };
            line = cat(&[&clean_head, b": ", &row]);
            if super::records::lossless_probe_version(before(&row, b" ")).is_some() {
                self.store_row(line);
                return None;
            }
            scrubbed_probe = true;
        } else if super::records::lossless_probe_candidate(tag, msg) {
            self.c[SHAPE].inc();
            return None;
        } else if DISP_INDEX.occurs_in(&line) {
            if line.len() > 512 {
                self.c[SHAPE].inc();
                return None;
            }
            let pre = before(&line, b": ");
            let w = |i| wn(pre, i);
            let d = if wc(pre) == 6 && display_uint(w(2), b"9999999") && display_uint(w(3), b"9999999") { diag(w(5), w(4), after(&line, b": ")) } else { None };
            let Some(d) = d else {
                self.c[SHAPE].inc();
                return None;
            };
            line = cat(&[&self.stamp, b" ", w(2), b" ", w(3), b" ", w(4), b" ", w(5), b": ", &d]);
            display = true;
        }
        if typed && !display && !valid_numeric {
            self.withhold(&mut line, b"");
        }
        let lc = lower(&line);
        let mut transport = None;
        {
            let l = &line;
            let head = sub(l, 19, 64);
            let tag = tag_of(head);
            let msg = after(l, b": ");
            if has2(l, b"TccCarPlay:", b"danpung-cp-link") {
                if tag == b"TccCarPlay" {
                    if let Some(m) = sh::cp_link_message(msg) {
                        self.sess(b"cp link summary", &[b"", b"", b"", b"", b"", &m]);
                        transport = Some(cat(&[b"danpung-cp-link ", &m]));
                    }
                }
                transport.as_ref()?;
            }
            // Every navigation pattern has this required literal. Skip nine
            // shell matchers for the much more frequent non-CarPlay rows.
            if has(l, b"CarPlay") && first_gm(l, &NAVK).is_some() {
                let sender = cat(&[wn(head, 0), b"/", wn(head, 1)]);
                let tb = sh::trim_start(msg);
                let started = tag == b"CarPlayService" && gm(tb, b"\\[ CarPlayService ] onSessionStarted() : transportType([01])");
                let (was, prev) = (self.nav.active, self.nav.sender.clone());
                let ok = self.nav.event(tag, msg, &self.stamp, &sender);
                if started {
                    self.nav_ret = if was == 1 { prev } else { B::new() };
                    self.nav_tr = after_last(tb, b"transportType(").to_vec();
                }
                if ok && self.nav.emit {
                    let s = self.nav.summary.clone();
                    self.sess(b"cp navaudio summary", &[b"", b"", b"", b"", b"", &s]);
                }
            }
            if self.pcm_dirty && self.pcm_min != self.minute() {
                self.pcm_flush();
            }
            if has(head, b"DanpungBt") && tag == b"DanpungBt" {
                if wn(head, 2) == b"I" {
                    if let Some(e) = sh::bt_guard_event(msg) {
                        self.signal_put(86 + e as usize, b"bt guard fired", nb(e).s());
                    }
                }
                return None;
            }
            let ended = has(&lc, b"airplay session ended:") || has(&lc, b"### failure: -6722");
            if (ended || has(&lc, b"teardown ") || has(&lc, b"received teardown")) && (tag == b"TccCarPlay" || tag == b"CarPlay_") {
                if let Some((ev, v)) = sh::cp_link_event(tag, msg) {
                    if ev == 12 {
                        self.signal_put(81, b"cp transport peer_teardown", b"");
                        transport = Some(b"cp transport peer_teardown".to_vec());
                    }
                    if ev == 19 || ev == 20 {
                        let pew: &[u8] = if ev == 19 { b"cp transport session_died" } else { b"cp transport session_ended" };
                        if self.sess(pew, &[nb(v).s()]) {
                            self.c[SIGNALS].inc();
                        }
                        transport = Some(cat(&[pew, b" err=", nb(v).s()]));
                    }
                }
                if ended && transport.is_none() {
                    return None;
                }
            }
            let is_media_v3 = tag == b"DanpungMedia" && sw(msg, b"media v=3 ");
            if is_media_v3 && !super::records::media_v3_bytes(msg) {
                self.c[SHAPE].inc();
                return None;
            }
            if RECK_INDEX.occurs_in(head) && !is_media_v3 {
                self.reconnect_note(tag, msg);
                if matches!(tag, b"DanpungMedia" | b"MediaFocusControl") && !media_v2 {
                    return None;
                }
            }
            if CLUK_INDEX.occurs_in(head) && (tag == b"ClusterManager" || tag == b"ClusterService") {
                let (p, t) = (wn(head, 0), wn(head, 1));
                if dig_le(p, 7) && dig_le(t, 7) {
                    let worker = cat(&[p, b".", t]);
                    self.hud_av_note(tag, wn(head, 2), msg, &worker);
                }
                return None;
            }
        }
        if let Some(body) = transport {
            line = cat(&[before(&line,b": "), b": ", &body]);
        }
        let header=before(&line,b": ");
        let tag=wn(header,5);
        let msg=after(&line,b": ");
        if !display && matches!(tag,b"DanpungPPOwner"|b"DanpungCpLanes"|b"DanpungLane"|b"DanpungPPSwitch")
            && sh::numeric_diagnostic(tag,msg).is_none() {
            let numeric=|word:&[u8]| -> bool { word.strip_prefix(b"status=").is_some_and(|v|dig_le(v,3)) };
            let safe=self.projection.projection_text(tag,msg).unwrap_or_else(|| {
                if numeric(msg) || msg.strip_prefix(b"aaside ").is_some_and(numeric) {msg.to_vec()} else { b"<WITHHELD>".to_vec() }
            });
            line=cat(&[header,b": ",&safe]);
        }
        let validated_probe = scrubbed_probe || typed_probe_line(&line);
        if !validated_probe {
            if private_label(&lc) || sh::private_detail_field(&lc) {
                let n = sh::private_detail_numbers(&lc);
                self.withhold(&mut line, &n);
            } else if PRIV_INDEX.occurs_in(&lc) || has2(&lc, b"avwidget", b"filename") {
                self.c[WITHHELD].inc();
                return None;
            }
        }
        let private_id = !validated_probe
            && (sh::private_detail_identity(sub(&line, 19, line.len())) || sh::private_network_text(&lc));
        let cut = line.len() > 512;
        let mut sess = SESSK_INDEX.occurs_in(&line) && self.sess_note(&line);
        if SIGK_INDEX.occurs_in(&lc) || has2(&lc, b"onscreen", b"()") {
            self.signal_note(&line);
        }

        if matches!(tag_of(sub(&line, 19, usize::MAX)), b"UsbHostManager" | b"UsbDeviceManager" | b"WifiService")
        {
            return None;
        }
        let sec: [u8; 14] = arr(&line);
        if self.sec != Some(sec) {
            let t = sh::sub_num(&line, 6, 2) * 3600 + sh::sub_num(&line, 9, 2) * 60 + sh::sub_num(&line, 12, 2);
            let mut el = 1;
            if let Some(old) = self.sec {
                el = t - self.sec_t;
                if sub(&line, 0, 5) != sub(&old, 0, 5) {
                    el += 86400;
                }
                if !(1..=86400).contains(&el) {
                    el = 1;
                }
            }
            self.sec = Some(sec);
            self.sec_t = t;
            self.alt = 0;
            self.tier0_counts = [0; 16];
            self.wireless_lines = 0;
            self.touch_ev_sec = 0;
            el = el.min(BURST);
            self.tokens = (self.tokens + el * 60).min(BURST);
            self.iap = (self.iap + el * 30).min(IAP_BURST);
        }
        if cut {
            self.c[CUT].inc();
        }
        let mut lc = lower(&line);
        if !validated_probe && (private_id || sh::private_network_text(&lc)) {
            line = cat(&[&self.stamp, b" <WITHHELD>"]);
            lc = lower(&line);
            self.c[WITHHELD].inc();
        }
        if !validated_probe && (SECRET_INDEX.occurs_in(&lc) || any_at(&lc, d6_at) || first_gm(&lc, &SECRET_P).is_some() || any_at(&lc, b64_at)) {
            self.withhold(&mut line, b"");
        }
        if has(&line, b" ActivityManager: ") && first_gm(&line, &AM_KEEP).is_none() && !ew(&line, b": <WITHHELD>") {
            self.c[AM_DROPPED].inc();
            return None;
        }
        let mut masks = Masker::default();
        if !validated_probe && NAMEK_INDEX.occurs_in(&line) {
            if !masks.mask_names(&mut line) {
                self.withhold(&mut line, b"");
            } else if masks.nhits != 0 {
                self.c[NAMED].inc();
            }
        }
        if !display && !validated_probe && has_identifier(&line) && !masks.mask_line(&mut line) {
            line = cat(&[&self.stamp, b" <WITHHELD mask failed>"]);
            self.c[WITHHELD].inc();
        }
        if masks.hits + masks.nhits != 0 {
            self.c[MASKED].inc();
        }
        // 식별자가 출력 경계에 걸쳐도 전체 값을 검사한 뒤 저장 길이를 제한한다.
        line.truncate(512);
        if !sess && self.alt < 16 && ALT_LITERALS_INDEX.occurs_in(&line) && first_gm(&line, &ALT).is_some() {
            self.alt += 1;
            sess = true;
        }
        let final_header = before(&line, b": ");
        let final_tag = wn(final_header, 5);
        let final_msg = after(&line, b": ");
        let is_touch_ev = (final_tag == b"aatouch" || sw(final_msg, b"aatouch "))
            && (has(final_msg, b" kind=ev ") || ew(final_msg, b" kind=ev"));
        let is_media_v3_line = final_tag == b"DanpungMedia" && sw(final_msg, b"media v=3 ");
        let is_media_unchanged = is_media_v3_line
            && (has(final_msg, b" changed=0 ") || ew(final_msg, b" changed=0"));
        if is_touch_ev {
            if self.touch_ev_sec >= 8 {
                self.c[RATE_DROPPED].inc();
                return None;
            }
            self.touch_ev_sec += 1;
        } else if is_media_unchanged {
            let m = self.minute();
            if self.media_v3_min != m {
                self.media_v3_min = m;
                self.media_v3_count = 0;
            }
            if self.media_v3_count >= 6 {
                self.c[RATE_DROPPED].inc();
                return None;
            }
            self.media_v3_count += 1;
        } else if sess {
            self.c[SESS_EXEMPT].inc();
        } else if wireless {
            if !wireless_key_event {
                if self.wireless_lines >= WIRELESS_LINES_PER_SECOND {
                    self.c[RATE_DROPPED].inc();
                    return None;
                }
                self.wireless_lines += 1;
            }
        } else if high_signal || scrubbed_probe || is_media_v3_line {
            let slot = tier0_slot(final_tag, final_msg);
            if self.tier0_counts[slot] >= 64 {
                self.c[RATE_DROPPED].inc();
                return None;
            }
            self.tier0_counts[slot] += 1;
        } else if iap2 {
            if iap2_blank {
                self.c[BLANK].inc();
                return None;
            }
            if self.iap <= 0 {
                self.c[RATE_DROPPED].inc();
                self.c[IAP_DROPPED].inc();
                return None;
            }
            self.iap -= 1;
        } else {
            if self.tokens <= 0 {
                self.c[RATE_DROPPED].inc();
                return None;
            }
            self.tokens -= 1;
        }
        self.store_row(line);
        None
    }

    fn store_row(&mut self, mut line: B) {
        if let Some(mem) = &mut self.memory {
            mem.detail.append(&line);
            return;
        }
        let size = line.len() as i32 + 1;
        if (ari(&self.fb, 0).wrapping_add(size) > FILE_CAP || ari(&self.fl, 0) >= FILE_LINES_CAP)
            && !self.rotate()
        {
            self.c[WRITE_FAILED].inc();
            return;
        }
        line.push(b'\n');
        if self.ring.as_mut().is_some_and(|f| f.write_all(&line).is_ok()) {
            self.c[STORED].inc();
            self.c[STORED_BYTES].add(size);
            let (l0, b0) = (ari(&self.fl, 0).wrapping_add(1), ari(&self.fb, 0).wrapping_add(size));
            set_at(&mut self.fl, 0, num_ctr(l0));
            set_at(&mut self.fb, 0, num_ctr(b0));
            if self.first == b"none" {
                self.first = self.stamp.to_vec();
            }
        } else {
            self.c[WRITE_FAILED].inc();
        }
        self.last = self.stamp.to_vec();
    }
}

impl DetailFilter {
    pub(crate) fn resume_ring_input(&mut self, skip: &[u8], seen: [bool; 2]) {
        self.gate.inherit(seen);
        self.inc = ew(skip, b"|0");
        self.replay = Gate::replay(skip);
    }

    pub(crate) fn admitted(&self) -> [bool; 2] { self.gate.admitted() }

    pub(crate) fn feed_ring_line(&mut self, system: bool, line: &[u8]) -> Result<FeedStatus, i32> {
        match self.body(line, Some(usize::from(system))) {
            Some(day) => Ok(FeedStatus::Reattach(String::from_utf8_lossy(&day).into_owned())),
            None => Ok(FeedStatus::Continue),
        }
    }
}

impl Filter for DetailFilter {
    fn feed_line(&mut self, line: &[u8]) -> Result<FeedStatus, i32> {
        match self.body(line, None) {
            Some(day) => {
                let s = String::from_utf8(day.clone()).unwrap_or_default();
                self.reattach = Some(day);
                Ok(FeedStatus::Reattach(s))
            }
            None => Ok(FeedStatus::Continue),
        }
    }

    fn finish(mut self, signal: Option<i32>) -> i32 {
        if self.pcm_dirty {
            self.pcm_flush();
        }
        self.ring = None;
        self.stats(false);
        if let Some(s) = signal {
            return 128 + s;
        }
        if !write_atomic(&pj(&self.dir, b"detail.done.tmp"), &pj(&self.dir, b"detail.done"), b"ok") {
            return 74;
        }
        if let Some(day) = self.reattach.take() {
            sh::request_reattach("reattach.detail", &day);
            return 76;
        }
        0
    }
}

fn tier0_slot(tag: &[u8], msg: &[u8]) -> usize {
    let lead = msg.split(|&b| b == b' ').next().unwrap_or_default();
    match (tag, lead) {
        (b"climprobe", _) | (_, b"climprobe") => 0,
        (b"ccbind", _) | (_, b"ccbind") => 1,
        (b"cpdisp", _) | (_, b"cpdisp") => 2,
        (b"aavcfg", _) | (_, b"aavcfg") => 3,
        (b"aadisp", _) | (_, b"aadisp") => 4,
        (b"aasnap", _) | (_, b"aasnap") => 5,
        (b"aacompact", _) | (_, b"aacompact") => 6,
        (b"aatouch", _) | (_, b"aatouch") => 7,
        (b"danpung-cpc-admit", _) | (_, b"danpung-cpc-admit") => 8,
        (b"DanpungMedia", _) => 9,
        (b"TccCarPlay", _) => 10,
        (b"CarPlayService", _) => 11,
        (b"DanpungClimate" | b"DanpungTheme", _) => 12,
        (b"DanpungPPOwner" | b"DanpungPPSwitch" | b"DanpungExistingAp", _) => 13,
        (b"DanpungLane" | b"DanpungCpLanes" | b"stockrestore", _) | (_, b"stockrestore") => 14,
        _ => 15,
    }
}

fn dalvik_diagnostic(msg: &[u8]) -> Option<(S, S)> {
    let scope: S = if has(msg, b"kr.danpung.") || has(msg, b"Lkr/danpung/") {
        b"kr.danpung"
    } else if has(msg, b"com.ev6.cpwl.Danpung") || has(msg, b"Lcom/ev6/cpwl/Danpung") {
        b"com.ev6.cpwl.Danpung"
    } else {
        return None;
    };
    let kinds: &[S] = &[b"Rejecting re-init", b"Could not find", b"VerifyError", b"NoSuchMethod", b"VFY:"];
    kinds.iter().copied().find(|kind| has(msg, kind)).map(|kind| (scope, kind))
}

pub(crate) fn high_signal(tag: &[u8], msg: &[u8]) -> bool {
    if tag == b"dalvikvm" {
        return dalvik_diagnostic(msg).is_some();
    }
    matches!(
        tag,
        b"TccCarPlay"
            | b"CarPlayService"
            | b"DanpungClimate"
            | b"DanpungCpLanes"
            | b"DanpungPPOwner"
            | b"DanpungLane"
            | b"DanpungExistingAp"
            | b"DanpungPPSwitch"
            | b"aaside"
            | b"aacompact"
            | b"aatouch"
            | b"aadisp"
            | b"aavcfg"
            | b"aactl"
            | b"aasnap"
            | b"ccbind"
            | b"climprobe"
            | b"cpdisp"
            | b"stockrestore"
    ) || (tag == b"DanpungTheme" && super::records::structured_tag_line(tag, msg).is_some())
        || (tag == b"DanpungMedia" && sw(msg, b"media v=3 "))
        || tag.starts_with(b"danpung-")
        || super::route::embedded(tag, msg)
}

const PRIVATE_LABELS: [S; 11] = [
    b"road=", b"pairingid", b"pairing_id", b"pairing id", b"pairing-id", b"identifier=",
    b"device_name=", b"devicename=", b"mac=", b"bssid=", b"vin=",
];

static DISP_INDEX: Literals = Literals::new(&DISP);
static RECK_INDEX: Literals = Literals::new(&RECK);
static CLUK_INDEX: Literals = Literals::new(&CLUK);
static PRIV_INDEX: Literals = Literals::new(&PRIV);
static SESSK_INDEX: Literals = Literals::new(&SESSK);
static SIGK_INDEX: Literals = Literals::new(&SIGK);
static SECRET_INDEX: Literals = Literals::new(&SECRET);
static NAMEK_INDEX: Literals = Literals::new(&NAMEK);
static ALT_LITERALS_INDEX: Literals = Literals::new(&ALT_LITERALS);
static PRIVATE_LABELS_INDEX: Literals = Literals::new(&PRIVATE_LABELS);

fn private_label(lc: &[u8]) -> bool {
    PRIVATE_LABELS_INDEX.occurs_in(lc)
}

/// Only the legacy compact display format allows a multi-word tag from
/// another app. Validate the original header before the generic scrubber
/// can turn a broken source into a plausible numeric screen observation.
fn legacy_compact_source(header: &[u8]) -> bool {
    // The timestamp has already been checked by DetailFilter::body.
    let mut fields = header.split(ifs).filter(|word| !word.is_empty()).skip(2);
    for _ in 0..2 {
        if !fields.next().is_some_and(|id| display_uint(id, b"9999999")) {
            return false;
        }
    }
    if !matches!(fields.next(), Some([b'V' | b'D' | b'I' | b'W' | b'E' | b'F'])) {
        return false;
    }
    let mut length = 0;
    for word in fields {
        length += word.len() + usize::from(length != 0);
        if length > 64 || !word.iter().all(|c| c.is_ascii_alphabetic() || matches!(c, b'_' | b'-')) {
            return false;
        }
    }
    length != 0
}

fn typed_probe_header_clean(header: &[u8]) -> bool {
    header.get(18) == Some(&b' ')
        && sh::stamp_shape(sub(header, 0, 18))
        && wc(header) == 6
        && header.iter().all(|b| b.is_ascii_graphic() || *b == b' ')
        && dig_le(wn(header, 2), 7)
        && dig_le(wn(header, 3), 7)
        && matches!(wn(header, 4), b"V" | b"D" | b"I" | b"W" | b"E")
        && (super::records::lossless_probe_version(wn(header, 5)).is_some() || matches!(
            wn(header, 5),
            b"DanpungClimate"
                | b"DanpungTheme"
                | b"DanpungExistingAp"
                | b"DanpungLane"
                | b"DanpungCpLanes"
                | b"DanpungPPOwner"
                | b"DanpungPPSwitch"
                | b"DanpungMedia"
                | b"TccCarPlay"
                | b"CarPlayService"
                | b"AAProjection"
                | b"danpung-cpc-admit"
                | b"climprobe"
                | b"aadisp"
                | b"aavcfg"
                | b"aatouch"
                | b"aacompact"
                | b"aasnap"
                | b"ccbind"
                | b"cpdisp"
                | b"stockrestore"
        ))
}

// 검증한 구조화 진단 레코드는 일반 로그의 장치 식별자·숫자 마스킹 대상에서 제외한다.
// 보관 파일을 다시 검사할 때도 숫자 PID/TID와 고정 허용 태그를 포함한 헤더 전체를 확인한다.
fn typed_probe_line(raw: &[u8]) -> bool {
    let header = before(raw, b": ");
    let body = after(raw, b": ");
    typed_probe_header_clean(header) && super::records::validated_diagnostic(wn(header, 5), body)
}

/// Scrubs PII (phones -> `<PHONE>`, MACs -> `<MAC>`, VINs/UUIDs/secrets -> `<MASKED>`) from a logcat
/// prefix/header before `: ` while preserving any leading `MM-DD HH:MM:SS.mmm ` timestamp.
fn scrub_probe_prefix(header: &[u8]) -> (B, bool) {
    let (stamp_part, rest) = if header.len() >= 19
        && sh::stamp_shape(sub(header, 0, 18))
        && header.get(18) == Some(&b' ')
    {
        (&header[..19], &header[19..])
    } else {
        (&b""[..], header)
    };
    let fallback = || -> (B, bool) {
        if stamp_part.is_empty() {
            (b"<MASKED>".to_vec(), true)
        } else {
            (cat(&[stamp_part, b"0 0 I <MASKED>"]), true)
        }
    };
    if rest.iter().any(|c| c.is_ascii_control() && *c != b'\t') {
        return fallback();
    }
    let (mut scrubbed, mut changed) = sh::mask_phones(rest);
    let mut masker = Masker::default();
    if NAMEK_INDEX.occurs_in(&scrubbed) && !masker.mask_names(&mut scrubbed)
        || !masker.mask_line(&mut scrubbed)
    {
        return fallback();
    }
    changed |= masker.hits + masker.nhits != 0;
    let lc = lower(&scrubbed);
    if private_label(&lc)
        || sh::private_detail_field(&lc)
        || PRIV_INDEX.occurs_in(&lc)
        || sh::private_detail_identity(&scrubbed)
        || sh::private_network_text(&lc)
        || SECRET_INDEX.occurs_in(&lc)
        || lc.starts_with(b"pi=")
        || lc.starts_with(b"pi:")
        || lc.starts_with(b"pi ")
        || any_at(&lc, d6_at)
        || first_gm(&lc, &SECRET_P).is_some()
        || any_at(&lc, b64_at)
    {
        return fallback();
    }
    (cat(&[stamp_part, &scrubbed]), changed)
}

const fn export_prefix(prefix: [u8; 3]) -> u32 {
    let [a, b, c] = prefix;
    u32::from_le_bytes([a.to_ascii_lowercase(), b.to_ascii_lowercase(), c.to_ascii_lowercase(), 0])
}
const fn export_prefix_slot(prefix: u32) -> usize {
    (prefix.wrapping_mul(0x9e3779b1) >> 24) as usize
}

const EXPORT_PRIVATE: u32 = 1 << 24;
const EXPORT_NAME: u32 = 1 << 25;
const EXPORT_KEY_MASK: u32 = 0x00ff_ffff;

const EXPORT_PRIVATE_LITERALS: &[&[S]] = &[
    super::records::LOSSLESS_V1,
    super::records::LOSSLESS_V2,
    &PRIVATE_LABELS,
    &PRIV,
    &SECRET,
    &[
        b"media v=2 ", b"btdump", b"avwidget", b"showdevicechangebroadcast", b"name",
        b"description", b"ssid", b"psk", b"pass", b"presharedkey", b"pre_shared_key",
        b"pre-shared", b"wep_key", b"sae_", b"wlx", b"serial", b"phone",
    ],
];

const fn add_export_prefix(table: &mut [u32; 256], lead: &[u8], skip: usize, flag: u32) {
    let prefix = export_prefix([lead[skip], lead[skip + 1], lead[skip + 2]]);
    let mut slot = export_prefix_slot(prefix);
    while table[slot] != 0 && table[slot] & EXPORT_KEY_MASK != prefix {
        slot = slot.wrapping_add(1) & 255;
    }
    table[slot] |= prefix | flag;
}

// Each legacy text rule needs at least one of these three-byte prefixes.
const EXPORT_PREFIXES: [u32; 256] = {
    let mut table = [0; 256];
    let mut g = 0;
    while g < EXPORT_PRIVATE_LITERALS.len() {
        let group = EXPORT_PRIVATE_LITERALS[g];
        let mut j = 0;
        while j < group.len() {
            add_export_prefix(&mut table, group[j], 0, EXPORT_PRIVATE);
            j += 1;
        }
        g += 1;
    }
    let mut j = 0;
    while j < SECRET_P.len() {
        add_export_prefix(&mut table, SECRET_P[j], 1, EXPORT_PRIVATE);
        j += 1;
    }
    // Two-byte " (" is checked directly. BTCMService also has name rules outside NAME_T.
    add_export_prefix(&mut table, b"removefactorydevice", 0, EXPORT_NAME);
    add_export_prefix(&mut table, b"; (", 0, EXPORT_NAME);
    let mut i = 0;
    while i < NAME_T.len() {
        let lead = NAME_T[i].3;
        if lead.len() >= 3 {
            add_export_prefix(&mut table, lead, 0, EXPORT_NAME);
        }
        i += 1;
    }
    table
};

fn export_prefix_flags(prefix: u32) -> u32 {
    let mut slot = export_prefix_slot(prefix);
    while let Some(candidate) = EXPORT_PREFIXES.get(slot).filter(|&&key| key != 0) {
        if candidate & EXPORT_KEY_MASK == prefix {
            return candidate & !EXPORT_KEY_MASK;
        }
        slot = slot.wrapping_add(1) & 255;
    }
    0
}

fn export_private_at(line: &[u8]) -> bool {
    let matches = |key: &[u8]| {
        line.get(..key.len()).is_some_and(|span| span.eq_ignore_ascii_case(key))
    };
    EXPORT_PRIVATE_LITERALS.iter().flat_map(|keys| keys.iter()).any(|key| matches(key))
        || SECRET_P.iter().any(|pattern| {
            let literal = pattern.strip_prefix(b"*").unwrap_or(pattern);
            matches(literal.split(|&b| b == b'[').next().unwrap_or(literal))
        })
}

const ASCII_DIGIT: u8 = 1;
const ASCII_HEX: u8 = 2;
const ASCII_WORD: u8 = 4;
const ASCII_B64: u8 = 8;
const ASCII_SPACE: u8 = 16;
const ASCII_CONTROL: u8 = 32;

const EXPORT_ASCII: [u8; 256] = {
    let mut table = [0; 256];
    let mut i = 0;
    while i < table.len() {
        let c = i as u8;
        table[i] = (if c.is_ascii_digit() { ASCII_DIGIT } else { 0 })
            | (if c.is_ascii_hexdigit() { ASCII_HEX } else { 0 })
            | (if c.is_ascii_alphanumeric() || c == b'_' { ASCII_WORD } else { 0 })
            | (if c.is_ascii_alphanumeric() || c == b'+' || c == b'/' { ASCII_B64 } else { 0 })
            | (if matches!(c, b' ' | b'\t' | b'\n') { ASCII_SPACE } else { 0 })
            | (if c.is_ascii_control() && c != b'\t' { ASCII_CONTROL } else { 0 });
        i += 1;
    }
    table
};

const MASK_NAME: u16 = 1 << 7;
const MASK_SERIAL: u16 = 1 << 8;
const ALL_MASK_PATTERNS: u16 = (MASK_SERIAL << 1) - 1;

fn mask_candidates(word: &[u8], fast: bool) -> u16 {
    if !fast {
        return ALL_MASK_PATTERNS;
    }
    let mut candidates = 0;
    let (mut hex, mut digits) = (0usize, 0usize);
    for (i, &c) in word.iter().enumerate() {
        let flags = EXPORT_ASCII[usize::from(c)];
        if sepc(c) && hex >= 2 {
            candidates |= 1;
        }
        if c == b'*' {
            candidates |= (1 << 1) | (1 << 2) | MASK_NAME;
        }
        if matches!(c, b'x' | b'X') && word.get(i.wrapping_sub(1)) == Some(&b'0') {
            candidates |= 1 << 4;
        }
        if c == b':' && word.get(i.wrapping_sub(4)..i).is_some_and(|p| p.eq_ignore_ascii_case(b"fe80")) {
            candidates |= 1 << 5;
        }
        if c.eq_ignore_ascii_case(&b's') && serial_at(word, i) {
            candidates |= MASK_SERIAL;
        }
        hex = if flags & ASCII_HEX != 0 { hex + 1 } else { 0 };
        digits = if flags & ASCII_DIGIT != 0 { digits + 1 } else { 0 };
        if hex >= 16 {
            candidates |= 1 << 3;
        }
        if digits >= 9 {
            candidates |= 1 << 6;
        }
    }
    candidates
}

fn append_mask_word(out: &mut B, word: &[u8]) {
    if !out.is_empty() {
        out.push(b' ');
    }
    out.extend_from_slice(word);
}
#[derive(Default)]
struct ExportScan {
    separator: Option<usize>,
    schema: bool,
    legacy: bool,
}

/// Small bounded lookahead at a digit-run boundary. The old phone/privacy
/// checks may recognize the tail of a dotted word, including a timestamp.
fn grouped_phone(raw: &[u8], i: usize, sep: u8) -> bool {
    let rest = raw.get(i + 1..).unwrap_or_default();
    let n = rest.iter().take(5).take_while(|c| c.is_ascii_digit()).count();
    (3..=4).contains(&n) && rest.get(n) == Some(&sep)
        && rest.get(n + 1..n + 5).is_some_and(|group| group.iter().all(u8::is_ascii_digit))
}

fn scan_export(raw: &[u8], edits: &mut Vec<(usize, usize)>) -> ExportScan {
    let mut scan = ExportScan::default();
    let (mut hex, mut digits, mut word, mut base64) = (0usize, 0usize, 0usize, 0usize);
    let (mut dots, mut digit_dashes, mut colons) = (0usize, 0usize, 0usize);
    let (mut token_start, mut token_edit) = (0, false);
    let (mut word_digits, mut possible_name) = (false, false);
    edits.clear();
    for (i, &c) in raw.iter().enumerate() {
        let flags = EXPORT_ASCII[usize::from(c)];
        let next = at(raw, i + 1);
        scan.schema |= c == b'v' && next == b'=';
        if c == b':' {
            if next == b' ' && scan.separator.is_none() {
                scan.separator = Some(i);
            }
            colons += 1;
            scan.legacy |= next == b':' || colons >= 7
                || raw.get(i.wrapping_sub(4)..i).is_some_and(|p| p.eq_ignore_ascii_case(b"fe80"));
        }
        if c == b'.' {
            dots += 1;
            scan.legacy |= dots >= 3;
        }
        if c == b'-' && digits != 0 && next.is_ascii_digit() {
            digit_dashes += 1;
            scan.legacy |= digit_dashes >= 2;
        }
        scan.legacy |= flags & ASCII_CONTROL != 0 || matches!(c, b'*' | b'+')
            || (c == b'(' && next.is_ascii_digit());
        if flags & ASCII_DIGIT == 0 {
            if (9..=11).contains(&digits) {
                edits.push((i - digits, i));
                token_edit = true;
            }
            if matches!(digits, 2 | 3) && matches!(c, b'.' | b' ') && grouped_phone(raw, i, c) {
                scan.legacy = true;
            }
            digits = 0;
        } else {
            digits += 1;
        }
        if flags & ASCII_SPACE != 0 {
            scan.legacy |= token_edit && i - token_start > 64;
            token_start = i + 1;
            token_edit = false;
        }
        if hex >= 2 && ((c == b' ' && d6_at(raw, i - 2)) || (sepc(c) && mac_at(raw, i - 2))) {
            scan.legacy = true;
        }
        if let Some([second, third]) = raw.get(i + 1..).and_then(|rest| rest.first_chunk::<2>()) {
            let prefix = export_prefix_flags(export_prefix([c, *second, *third]));
            if prefix & EXPORT_PRIVATE != 0 && export_private_at(&raw[i..]) {
                scan.legacy = true;
                scan.schema |= super::records::LOSSLESS_V1.iter().chain(super::records::LOSSLESS_V2)
                    .any(|key| raw[i..].starts_with(key));
            }
            scan.legacy |= c.eq_ignore_ascii_case(&b'p') && second.eq_ignore_ascii_case(&b'i')
                && b" =:".contains(third);
            possible_name |= prefix & EXPORT_NAME != 0;
        }
        possible_name |= c == b' ' && next == b'(';
        hex = if flags & ASCII_HEX != 0 { hex + 1 } else { 0 };
        base64 = if flags & ASCII_B64 != 0 { base64 + 1 } else { 0 };
        if flags & ASCII_WORD != 0 {
            word += 1;
            word_digits |= flags & ASCII_DIGIT != 0;
        } else {
            word = 0;
            word_digits = false;
        }
        scan.legacy |= hex >= 12 || base64 >= 40 || (word >= 17 && word_digits);
    }
    if (9..=11).contains(&digits) {
        edits.push((raw.len() - digits, raw.len()));
        token_edit = true;
    }
    scan.legacy |= token_edit && raw.len() - token_start > 64;
    // All name cuts are conditional on a known tag and a matching lead.
    scan.legacy |= possible_name && NAMEK_INDEX.occurs_in(raw) && NAME_TAGS.iter().any(|(pattern, group)| {
        let tag = sub(pattern, 1, pattern.len().saturating_sub(2));
        has(raw, tag) && (*group == 2 || NAME_T.iter().any(|(g, _, _, lead, _)| g == group && has(raw, lead)))
    });
    scan
}

#[derive(Clone, Copy)]
enum ExportClass { Borrowed, Typed, General, Withheld }

#[derive(Clone, Copy)]
enum ExportReason { Unchanged, Schema, Number, Mask, Private, Secret, Identity, Long }

enum ExportValue {
    Raw,
    Scratch,
    Owned(B),
    Rejected,
}

#[derive(Default)]
pub(crate) struct DetailExport {
    edits: Vec<(usize, usize)>,
    row: B,
    classes: [u64; 4],
    reasons: [u64; 8],
    input_bytes: u64,
    output_bytes: u64,
    scratch_growths: u64,
    owned_rows: u64,
}

impl DetailExport {
    fn prepare(&mut self, logical: &str, raw: &[u8]) -> ExportValue {
        let caps = (self.edits.capacity(), self.row.capacity());
        let (value, class, reason) = self.classify(logical, raw);
        self.scratch_growths += u64::from(caps.0 != self.edits.capacity())
            + u64::from(caps.1 != self.row.capacity());
        self.classes[class as usize] += 1;
        self.reasons[reason as usize] += 1;
        self.input_bytes += raw.len() as u64;
        self.output_bytes += match &value {
            ExportValue::Raw => raw.len() as u64,
            ExportValue::Scratch => self.row.len() as u64,
            ExportValue::Owned(row) => { self.owned_rows += 1; row.len() as u64 }
            ExportValue::Rejected => 10,
        };
        value
    }

    fn classify(&mut self, logical: &str, raw: &[u8]) -> (ExportValue, ExportClass, ExportReason) {
        let scan = scan_export(raw, &mut self.edits);
        let stamped = sh::stamp_shape(sub(raw, 0, 18));
        if scan.schema {
            if let Some(value) = typed_export(raw, scan.separator, stamped) {
                return match value {
                    Cow::Borrowed(b"<WITHHELD>") => (ExportValue::Rejected, ExportClass::Withheld, ExportReason::Schema),
                    Cow::Borrowed(_) => (ExportValue::Raw, ExportClass::Typed, ExportReason::Schema),
                    Cow::Owned(bytes) => (ExportValue::Owned(bytes), ExportClass::Typed, ExportReason::Schema),
                };
            }
        }
        if scan.legacy {
            let (row, reason) = export_line_sanitized(logical, raw, stamped, true);
            let class = match reason {
                ExportReason::Private | ExportReason::Secret | ExportReason::Identity => ExportClass::Withheld,
                _ => ExportClass::General,
            };
            return (ExportValue::Owned(row), class, reason);
        }
        if self.edits.is_empty() {
            return (ExportValue::Raw, ExportClass::Borrowed, ExportReason::Unchanged);
        }
        // The oracle rejoins IFS words with single spaces only if a substitution
        // took place. Accumulate each unchanged span before copying it once.
        self.row.clear();
        let mut pos = 0;
        let mut edit = self.edits.iter().peekable();
        for token in raw.split(ifs) {
            if !token.is_empty() {
                if !self.row.is_empty() {
                    self.row.push(b' ');
                }
                let end = pos + token.len();
                let mut start = pos;
                while let Some(&&(a, b)) = edit.peek() {
                    if a >= end {
                        break;
                    }
                    let Some(span) = raw.get(start..a).filter(|_| a < b && b <= end) else {
                        return (ExportValue::Rejected, ExportClass::Withheld, ExportReason::Mask);
                    };
                    self.row.extend_from_slice(span);
                    self.row.extend_from_slice(b"<NUM>");
                    start = b;
                    edit.next();
                }
                let Some(span) = raw.get(start..end) else {
                    return (ExportValue::Rejected, ExportClass::Withheld, ExportReason::Mask);
                };
                self.row.extend_from_slice(span);
            }
            pos += token.len() + 1;
        }
        (ExportValue::Scratch, ExportClass::General, ExportReason::Number)
    }

    pub(crate) fn line<'a>(&'a mut self, logical: &str, raw: &'a [u8]) -> Cow<'a, [u8]> {
        match self.prepare(logical, raw) {
            ExportValue::Raw => Cow::Borrowed(raw),
            ExportValue::Scratch => Cow::Borrowed(&self.row),
            ExportValue::Owned(row) => Cow::Owned(row),
            ExportValue::Rejected => Cow::Borrowed(b"<WITHHELD>"),
        }
    }

    pub(crate) fn long_line(&mut self, consumed_bytes: usize) {
        self.classes[ExportClass::Withheld as usize] += 1;
        self.reasons[ExportReason::Long as usize] += 1;
        self.input_bytes += consumed_bytes as u64;
        self.output_bytes += 10;
    }

    pub(crate) fn report(&self) -> String {
        let [borrowed, typed, general, withheld] = self.classes;
        let [unchanged, schema, number, mask, private, secret, identity, long] = self.reasons;
        format!(
            "SANITIZE borrowed={borrowed} typed={typed} general={general} withheld={withheld} input_line_bytes={} output_line_bytes={} scratch_growths={} owned_rows={} unchanged={unchanged} schema={schema} number={number} mask={mask} private={private} secret={secret} identity={identity} long={long}",
            self.input_bytes, self.output_bytes, self.scratch_growths, self.owned_rows,
        )
    }
}

/// Reapply privacy rules to older archives before copying text to USB.
pub(crate) fn export_line<'a>(name: &str, raw: &'a [u8]) -> Cow<'a, [u8]> {
    let mut scratch = DetailExport::default();
    match scratch.prepare(name, raw) {
        ExportValue::Raw => Cow::Borrowed(raw),
        ExportValue::Scratch => Cow::Owned(scratch.row),
        ExportValue::Owned(row) => Cow::Owned(row),
        ExportValue::Rejected => Cow::Borrowed(b"<WITHHELD>"),
    }
}

#[cfg(test)]
pub(crate) fn export_line_oracle<'a>(name: &str, raw: &'a [u8]) -> Cow<'a, [u8]> {
    let separator = raw.windows(2).position(|pair| pair == b": ");
    let stamped = sh::stamp_shape(sub(raw, 0, 18));
    typed_export(raw, separator, stamped)
        .unwrap_or_else(|| Cow::Owned(export_line_sanitized(name, raw, stamped, false).0))
}

fn typed_export(raw: &[u8], separator: Option<usize>, stamped: bool) -> Option<Cow<'_, [u8]>> {
    if let Some(i) = separator {
        let header = sub(raw, 0, i);
        let body = sub(raw, i.wrapping_add(2), raw.len());
        let tag = if stamped && header.get(18) == Some(&b' ') && wc(header) >= 6 {
            wn(header, 5)
        } else {
            sh::trim_start(header)
        };
        if typed_probe_header_clean(header) && super::records::validated_diagnostic(wn(header, 5), body) {
            return Some(Cow::Borrowed(raw));
        }
        if let Some(verified_body) = super::records::verified_probe_body(tag, body)
            .filter(|_| !raw.iter().any(|c| c.is_ascii_control() && *c != b'\t'))
        {
            let (clean_header, _) = scrub_probe_prefix(header);
            return Some(Cow::Owned(cat(&[&clean_header, b": ", &verified_body])));
        }
        if super::records::lossless_probe_candidate(tag, body) {
            return Some(Cow::Borrowed(b"<WITHHELD>"));
        }
    } else if typed_probe_line(raw) {
        return Some(Cow::Borrowed(raw));
    }
    None
}
fn export_line_sanitized(name: &str, raw: &[u8], stamped: bool, fast: bool) -> (B, ExportReason) {
    let lc = lower(raw);
    let stamp = if stamped {
        sub(raw, 0, 18)
    } else {
        b""
    };
    let withheld = || {
        if stamp.is_empty() {
            b"<WITHHELD>".to_vec()
        } else {
            cat(&[stamp, b" <WITHHELD>"])
        }
    };
    if has(raw, b"media v=2 ") {
        return (withheld(), ExportReason::Secret);
    }
    if private_label(&lc) || sh::private_detail_field(&lc) {
        return (cat(&[&withheld(), &sh::private_detail_numbers(&lc)]), ExportReason::Private);
    }
    if (name.starts_with("conn.txt") && has(&lc, b"btdump v=1"))
        || PRIV_INDEX.occurs_in(&lc)
        || has2(&lc, b"avwidget", b"filename")
        || sh::private_network_text(&lc)
        || SECRET_INDEX.occurs_in(&lc)
        || lc.starts_with(b"pi=")
        || lc.starts_with(b"pi:")
        || lc.starts_with(b"pi ")
        || any_at(&lc, d6_at)
        || first_gm(&lc, &SECRET_P).is_some()
        || any_at(&lc, b64_at)
        || raw.iter().any(|c| c.is_ascii_control() && *c != b'\t')
    {
        return (withheld(), ExportReason::Secret);
    }
    let (mut line, phone_changed) = sh::mask_phones(raw);
    if sh::private_detail_identity(&line) {
        return (withheld(), ExportReason::Identity);
    }
    let mut masker = Masker::default();
    if NAMEK_INDEX.occurs_in(&line) && !masker.mask_names(&mut line) || !masker.mask_line_impl(&mut line, fast) {
        return (withheld(), ExportReason::Secret);
    }
    let changed = phone_changed || masker.hits != 0 || masker.nhits != 0;
    (line, if changed { ExportReason::Mask } else { ExportReason::Unchanged })
}

#[cfg(test)]
mod tests {
    use super::super::glob::replace_all;
    use super::*;

    #[test]
    fn pattern_shortcuts_have_a_required_literal_in_every_rule() {
        assert!(NAVK.iter().all(|pat| has(pat, b"CarPlay")));
        assert!(ALT.iter().all(|pat| ALT_LITERALS_INDEX.occurs_in(pat)));
    }

    #[test]
    fn identifier_candidates_match_every_detector_on_partial_and_mixed_rows() {
        let check = |s: &[u8]| assert_eq!(has_identifier(s), any_id(s, &IDS), "{s:?}");
        for key in [
            b"00:11:22:33:44:55".as_slice(), b"aa_bb_cc_dd_ee_ff", b"aa-0*",
            b"**:33:", b"x***", b"012345678", b"abcdef012345abcd", b"0x012345abcdef",
            b"Fe80:", b"SERIal", b"abc\x00", b"\0\xff",
        ] {
            for start in 0..=key.len() {
                for end in start..=key.len() {
                    let token = &key[start..end];
                    check(token);
                    check(&[b"11-15 07:15:00.000 48 72 I test: ".as_slice(), token, b" x="].concat());
                    check(&[token,token].concat());
                }
            }
        }
        let mut state = 0x0012_3456u32;
        for len in 0..=127 {
            let mut row = [0; 128];
            for _ in 0..32 {
                let alphabet = b"0123456789*:_-xyzFfEeABCd\t\n ";
                for c in &mut row[..len] {
                    state = state.wrapping_mul(1664525).wrapping_add(1013904223);
                    *c = alphabet[(state >> 24) as usize % alphabet.len()];
                }
                check(&row[..len]);
            }
        }
    }

    #[test]
    fn export_byte_scan_matches_legacy_oracle() {
        let prefixes: &[&[u8]] = &[
            b"", b"02-03 12:34:56.237 111 222 I TccCarPlay: ",
            b"02-03 12:34:56.000 1234 5678 I Other: ",
            b"02-03 12:34:56.988 111 222 D DanpungPPOwner: ",
            b"02-03 12:34:56.005 111 222 D PhoneProjection: ",
            b"02-03 12:34:56.000 111 222 I BTCMService: ",
        ];
        let bodies: &[&[u8]] = &[
            b"", b"ordinary state ready", b"status=2 action=render done count=8",
            b"frame queued to surface", b"cp fresh bond attach allowed during aa",
            b"AA BB CC DD EE FF", b"aaB CC DD EE FF A9", b"0XABCDEF123456",
            b"ABCDEF123456", b"ABCD5FGH6JKLMN7RS", b"333333333", b"010 5555 0100",
            b"202.555.0100", b"(202) 555 0100", b"02-555-0100", b"fe80: ",
            b"example@invalid.example", b"192.0.2.1", b"123e4567-e89b-12d3-a456-426614174000",
            b"ab:cd:ef:12:34:56", b"ab:cd:**", b"a***", b"pi value",
            b"peer ab_cd_ef_fa_ce_bd", b"peer AB_CD_EF_AB_CD_EF",
            b"SrC ok imEi:TEST", b"serial TEST_CANARY", b"DeviceID=TEST_CANARY",
            b"WLX00 stuff", b"SaE_key value", b"road=2:TEST_CANARY direction=3",
            b"dEsTiNaTiOn_NaMe TEST_CANARY", b"maneuver TEST_CANARY description",
            b"requestWLDeviceConnectStatusUpdate [TEST_CANARY], connectStatus (2)",
            b"AirPlay session started: From=TEST_CANARY D=2", b"; (TEST_CANARY)",
            b"device name is TEST_CANARY", b"SSID=TEST_CANARY", b"media v=2 keep=false",
            b"avwidget filename", b"btdump v=1", b"utf8 \xed\x95\x9c\xea\xb8\x80", b"bad \xff\0",
            b"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAB", b"foo <WITHHELD>",
        ];
        for prefix in prefixes {
            for body in bodies {
                let row = cat(&[prefix, body]);
                for name in ["detail.txt", "conn.txt.1", "events.txt", "sysinfo.txt"] {
                    assert_eq!(export_line(name, &row), export_line_oracle(name, &row), "{name}: {row:?}");
                }
            }
        }
        for row in [b"peer ab_cd_ef_fa_ce_bd", b"peer AB_CD_EF_AB_CD_EF"] {
            assert_eq!(export_line("detail.txt", row).as_ref(), b"peer <MAC>");
        }

        // All byte values at each position, including malformed UTF-8 and control bytes.
        for seed in [
            b"ordinary state ready".as_slice(),
            b"02-03 12:34:56.008 1234 5678 I TccCarPlay: frame ready",
            b"02-03 12:34:56.209 12 34 I Other: AA BB CC DD EE FG",
        ] {
            let mut row = seed.to_vec();
            for i in 0..seed.len() {
                for byte in 0..=u8::MAX {
                    row[i] = byte;
                    assert_eq!(export_line("detail.txt", &row), export_line_oracle("detail.txt", &row), "{i} {byte}");
                }
                row[i] = seed[i];
            }
        }
        assert!(matches!(
            export_line("detail.txt", b"02-03 12:34:56.237 111 222 I TccCarPlay: ordinary state ready"),
            Cow::Borrowed(_)
        ));
    }

    #[test]
    fn export_workspace_matches_oracle_across_overlapping_patterns() {
        let mut scratch = DetailExport::default();
        let mut random = 0x9be2a020u32;
        let tokens: &[&[u8]] = &[
            b" {x:y}", b"/a/b/c", b"1.2.3.4", b"10e-2", b"200 234 6789",
            b"010 4444 8888", b"1-212-555-0123", b"(+82) 10 5555 0100",
            b"ab:c0:dE:01:23:45", b"a1-b2-c3-d4-e5-f6", b"a0_**_**",
            b"ab-ad:7a*4", b"123456789", b"foo=333333333", b"1234567890123456",
            b"c123456789abc", b"a***b****", b"0x123456abcdef;9", b"fe80::cd20:324e",
            b"xx00112233aa", b"serial = TEST_CANARY", b"phone=TEST_CANARY", b"secret=TEST_CANARY",
            b"WiFiMACAddress <TEST_CANARY>", b"road=99:TEST_CANARY turn=3",
            b"payload abcdefghijklmnopqrstuvwxyz1234567890abcd", b"device name is TEST_CANARY",
            b"firmware.ok", b"\xe1\x80\x80 tainted \0", b"\xf0\x9f\x8e\xb5", b"word",
            b"cpdim v=no", b"  cpuisync v=0", b"plain", b": ", b"cpdim",
        ];
        for i in 0..6000 {
            let mut row = if i % 2 == 0 {
                b"12-01 13:15:18.147   123 456 I BTCMService: ".to_vec()
            } else {
                B::new()
            };
            for _ in 0..(i % 7 + 1) {
                random = random.wrapping_mul(1664525).wrapping_add(1013904223);
                row.extend_from_slice(tokens[(random >> 12) as usize % tokens.len()]);
                row.extend_from_slice(if random & 1 == 0 { b"\t  " } else { b" " });
            }
            let expected = export_line_oracle("detail.txt", &row);
            assert_eq!(scratch.line("detail.txt", &row), expected, "case={i}, row={row:?}");
        }
        for raw in [
            b"     ordinary\t foo=333333333  more  ".as_slice(),
            b"     ordinary\t foo=333333333  more  secret=CANARY",
            b"abc:def 011 5555 0100 <WITHHELD>",
        ] {
            assert_eq!(scratch.line("detail.txt", raw), export_line_oracle("detail.txt", raw));
        }
        assert!(scratch.report().contains("scratch_growths="));
    }
    #[test]
    #[ignore = "run explicitly in release mode to measure the sanitizer"]
    fn bench_export_line_against_legacy_oracle() {
        use std::{hint::black_box, time::Instant};
        let data = if let Some(dir) = std::env::var_os("DP_DETAIL_BENCH_DIR") {
            ["detail.txt", "detail.txt.1", "detail.txt.2"].map(|name| {
                fs::read(PathBuf::from(&dir).join(name)).expect("read benchmark detail stream")
            }).concat()
        } else {
            let bodies = [
                "ordinary state ready", "status=2 action=render done count=8",
                "frame queued to surface", "buffer state ready input level=7",
                "cp fresh bond attach allowed during aa", "projection state resumed",
            ];
            let mut data = B::new();
            for i in 0..120_000 {
                writeln!(&mut data,
                    "02-03 12:34:56.{:03} 111 222 I TccCarPlay: {}",
                    i % 1000, bodies[i % bodies.len()],
                ).unwrap();
            }
            data
        };
        let rows: Vec<_> = data.strip_suffix(b"\n").unwrap_or(&data).split(|&b| b == b'\n').collect();
        let mut stats = DetailExport::default();
        let mut modified = 0usize;
        for (i, row) in rows.iter().enumerate() {
            let fast = stats.line("detail.txt", row);
            let oracle = export_line_oracle("detail.txt", row);
            assert!(fast == oracle, "sanitizer mismatch at benchmark row {i}");
            modified += usize::from(fast.as_ref() != *row);
        }
        let benchmark = |fast: bool| {
            let mut scratch = DetailExport::default();
            let start = Instant::now();
            for row in &rows {
                if fast {
                    black_box(scratch.line("detail.txt", black_box(row)));
                } else {
                    black_box(export_line_oracle("detail.txt", black_box(row)));
                }
            }
            start.elapsed()
        };
        let mut fast = Vec::new();
        let mut oracle = Vec::new();
        let mut sha_only = Vec::new();
        for i in 0..5 {
            if i % 2 == 0 {
                fast.push(benchmark(true));
                oracle.push(benchmark(false));
            } else {
                oracle.push(benchmark(false));
                fast.push(benchmark(true));
            }
            let start = Instant::now();
            let mut sha = crate::ctl::collect::Sha256::new();
            for block in data.chunks(64 * 1024) {
                sha.update(black_box(block));
            }
            black_box(sha.finish());
            sha_only.push(start.elapsed());
        }
        fast.sort_unstable();
        oracle.sort_unstable();
        sha_only.sort_unstable();
        replyln!("rows={} bytes={} parity=ok changed_rows={modified} fast_ms={:.3} fast_min_ms={:.3} fast_max_ms={:.3} oracle_ms={:.3} oracle_min_ms={:.3} oracle_max_ms={:.3} sha_ms={:.3} speedup={:.2}x\n{}",
            rows.len(), data.len(),
            fast[2].as_secs_f64() * 1000.0, fast[0].as_secs_f64() * 1000.0, fast[4].as_secs_f64() * 1000.0,
            oracle[2].as_secs_f64() * 1000.0, oracle[0].as_secs_f64() * 1000.0, oracle[4].as_secs_f64() * 1000.0,
            sha_only[2].as_secs_f64() * 1000.0, oracle[2].as_secs_f64() / fast[2].as_secs_f64(),
            stats.report(),
        );
    }
    #[test]
    fn redacts_identity_that_straddles_the_detail_output_limit() {
        let dir = std::env::temp_dir().join(format!("dcore-detail-boundary-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let mut filter = DetailFilter::open(&dir, &Start::default()).unwrap();
        for (secret, fragment) in [("A2:B3:C4:D5:E6:F7", "A2:B3:C4"), ("9327146802", "93271468")] {
            let mut line = "01-31 12:34:56.001 19 22 I TccCarPlay: AC : Send <- ".to_owned();
            let boundary = 512 - fragment.len();
            while line.len() + 2 <= boundary {
                line.push_str("x ");
            }
            if line.len() < boundary {
                line.push(' ');
            }
            line.push_str(secret);
            filter.feed_line(line.as_bytes()).unwrap();
            let bytes = fs::read(dir.join("detail.txt")).unwrap();
            assert!(!bytes.windows(fragment.len()).any(|w| w == fragment.as_bytes()));
            assert!(bytes.split(|b| *b == b'\n').all(|l| l.len() <= 512));
        }
        assert_eq!(filter.c[STORED].v, 2);
        drop(filter);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn saturated_buckets_preserve_diagnostics_and_privacy() {
        let dir = std::env::temp_dir().join(format!("dcore-detail-budget-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let mut f = DetailFilter::open(&dir, &Start::default()).unwrap();
        let row = |tag: &str, msg: &str| format!("01-31 12:34:56.001 19 22 I {tag}: {msg}");
        for _ in 0..64 {
            f.feed_line(row("HfDeviceBTCMSppApi", "connectedAddress 01:02:03:04:05:06").as_bytes())
                .unwrap();
            f.feed_line(row("iAP2", "iAP2LinkActionHandleData AA BB CC DD EE FF").as_bytes())
                .unwrap();
        }
        assert_eq!(f.tokens, BURST);
        assert_eq!(f.iap, IAP_BURST);
        for _ in 0..=BURST {
            f.feed_line(row("Iap2Service", "state ordinary").as_bytes()).unwrap();
        }
        for _ in 0..=IAP_BURST {
            f.feed_line(row("iAP2", "state ordinary").as_bytes()).unwrap();
        }
        assert_eq!(f.c[RATE_DROPPED].v, 2);
        for (tag, msg) in [
            ("iAP2", "AC : Recv -> state=1"),
            ("iAP2", "AC : Send <- state=2"),
            ("TccCarPlay", "diagnostic marker"),
            ("CarPlayService", "transition=2"),
            ("DanpungExistingAp", "status=1"),
            ("DanpungPPOwner", "status=2"),
            ("DanpungPPSwitch", "status=3"),
            ("DanpungLane", "aaside status=4"),
            ("DanpungCpLanes", "status=5"),
            ("DanpungClimate", "phase=1"),
            ("Iap2Service", "danpung-event step=1"),
        ] {
            f.feed_line(row(tag, msg).as_bytes()).unwrap();
            assert!(
                fs::read_to_string(dir.join("detail.txt")).unwrap().contains(msg),
                "{tag} {msg}"
            );
        }
        for secret in [
            "ssid=PRIVATE_CANARY",
            "psk=PRIVATE_CANARY",
            "pairingId=PRIVATE_CANARY",
            "vehicle KMHZZZ12ZAB123456",
            "net 192.0.2.33",
            "call 010-3456-9876",
            "peer 0a:1b:2c:3d:4e:5f",
            "road=PRIVATE_CANARY",
        ] {
            f.feed_line(row("TccCarPlay", secret).as_bytes()).unwrap();
        }
        assert_eq!(f.c[RATE_DROPPED].v, 2);
        assert_eq!(f.finish(None), 0);
        let out = fs::read_to_string(dir.join("detail.txt")).unwrap();
        for private in [
            "PRIVATE_CANARY",
            "KMHZZZ12ZAB123456",
            "192.0.2.33",
            "010-3456-9876",
            "0a:1b:2c:3d:4e:5f",
        ] {
            assert!(!out.contains(private), "{private}");
        }
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn r6_wireless_budget_and_ring_admission() {
        let dir = std::env::temp_dir().join(format!("dcore-r6-wireless-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let mut detail = DetailFilter::open(&dir, &Start::default()).unwrap();
        let row = |level, tag, msg| format!("12-01 09:00:00.001 101 202 {level} {tag}: {msg}");
        for _ in 0..12 {
            for tag in ["hostapd", "wpa_supplicant"] {
                detail.feed_line(row("I", tag, "ordinary").as_bytes()).unwrap();
            }
        }
        detail.feed_line(row("E", "hostapd", "failed").as_bytes()).unwrap();
        detail.feed_line(row("I", "wpa_supplicant", "CTRL-EVENT-CONNECTED").as_bytes()).unwrap();
        assert_eq!(detail.tokens, BURST);
        assert_eq!(detail.c[STORED].v, 12);
        assert_eq!(detail.c[RATE_DROPPED].v, 14);
        detail.tokens = 0;
        detail.iap = 0;
        detail.tier0_counts.fill(64);
        for (tag, body) in [
            ("TccCarPlay", "[AirPlay] ### cpdim v=1 seq=3"),
            ("OEMRenderer", "cpinfo_appear v=2 mode=auto"),
            ("cpnight_tx", "v=1 seq=1"),
            ("DanpungTheme", "cpappear v=2 state=dark"),
            ("DanpungTheme", "cpuisync v=2 pref=2"),
            ("DanpungLane", "src=cp cptheme_neg v=1 state=ok"),
            ("DanpungClimate", "climbridge v=1 side=dcore stage=hello rc=0 n=1"),
        ] {
            assert!(high_signal(tag.as_bytes(), body.as_bytes()));
            let canonical = sh::numeric_diagnostic(tag.as_bytes(), body.as_bytes()).unwrap();
            assert!(sh::mirrored_diagnostic(&canonical));
            detail.feed_line(row("I", tag, body).as_bytes()).unwrap();
        }
        assert!(high_signal(b"dalvikvm", b"VFY: rejecting Lkr/danpung/cpc/Foo;"));
        assert!(!high_signal(b"dalvikvm", b"VFY: rejecting other.Class"));
        for invalid in [
            b"DanpungTheme: cpdim stage=privatecanary".as_slice(),
            b"DanpungClimate: climbridge v=2 state=ready",
            b"DanpungClimate: climbridge v=1 backend=bcm_vr",
            b"TccCarPlay: [AirPlay] ### cpdim v=1 src=cp stage=privatecanary",
        ] {
            assert_eq!(export_line("detail.txt", invalid).as_ref(), b"<WITHHELD>");
            assert_eq!(export_line_oracle("detail.txt", invalid).as_ref(), b"<WITHHELD>");
        }
        assert_eq!(detail.c[STORED].v, 19);
        assert_eq!(detail.c[RATE_DROPPED].v, 14);
        assert_eq!(detail.finish(None), 0);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn numeric_diagnostics_reach_both_basic_files_and_detail() {
        use crate::logd::BasicFilter;
        let dir = std::env::temp_dir().join(format!("dcore-detail-schema-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let mut f = DetailFilter::open(&dir, &Start::default()).unwrap();
        let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
        for key in [
            "climprobe",
            "aadisp",
            "aavcfg",
            "aatouch",
            "aacompact",
            "aasnap",
            "ccbind",
            "cpdisp",
        ] {
            let row = format!("01-31 12:34:56.001 19 22 I {key}: v=1 seq=8");
            basic.feed_line(row.as_bytes()).unwrap();
            f.feed_line(row.as_bytes()).unwrap();
        }
        assert_eq!(basic.finish(None), 0);
        assert_eq!(f.finish(None), 0);
        for file in ["events.txt", "navlog.txt", "detail.txt"] {
            let rows = fs::read_to_string(dir.join(file)).unwrap();
            for key in [
                "climprobe",
                "aadisp",
                "aavcfg",
                "aatouch",
                "aacompact",
                "aasnap",
                "ccbind",
                "cpdisp",
            ] {
                assert_eq!(
                    rows.matches(&format!("{key}: {key} v=1 seq=8")).count(),
                    1,
                    "{file} {rows}"
                );
            }
        }
        let stats = fs::read_to_string(dir.join("filter.stats")).unwrap();
        assert!(stats.lines().any(|s| s == "accepted_lines=8"));
        assert!(stats.lines().any(|s| s == "last_stamp_lines=8"));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn r3_producer_records_survive_saturated_detail_and_usb_export() {
        use crate::logd::BasicFilter;
        let dir = std::env::temp_dir().join(format!("dcore-r3-producers-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
        let mut detail = DetailFilter::open(&dir, &Start::default()).unwrap();
        let stamp = "01-31 12:34:56.001";
        let aa = "2026-12-01 12:34:56.001 t=1500000000000 up=123 src=aa ";
        let stock = "2026-12-01 12:34:56.001 t=1500000000000 up=123 src=stocknavi ";
        let probe = "climprobe v=1 abi=0xffffffffffffffff backend=bcm_vr usm_opt=-9,-9,-9,-9 usm_st=2,2,2,2 bcm_opt=2,2,0,0 bcm_st=8,2,0,0 vr_opt=2 caps=0x3fffff last_wr=0,8,0x020a,0,8,20 fb=1";
        let admit = "danpung-cpc-admit v=1 ord=1 hook=2 ps=0 cs=1 wl=1 ad=2 la=2 of=15 ap=15 st=9";
        let rows = [
            ("DanpungClimate", "", probe),
            ("TccCarPlay", "[AirPlay] ### ", admit),
            ("TccCarPlay", "", admit),
            ("DanpungLane", aa, "aadisp v=1 seq=1 dm=1280x720@240 sv=1280x720@0,-1 parent=1280x720 lp=-1,-1 wide=0 fix=null"),
            ("DanpungLane", aa, "aacompact v=2 seq=2 vid=1920x1080 margin=0x0 reg=1920x1080 surf=1280x720 den=1280x720 dpi=240 real=160"),
            ("DanpungLane", aa, "aatouch v=1 seq=3 kind=ev act=0 raw=-1,80 out=0,120 den=1280x720 off=0,-1"),
            ("DanpungLane", aa, "aatouch v=1 seq=4 kind=sum n=30 raw_min=0,0 raw_max=1279,719 out_min=0,0 out_max=1919,1079 den=1280x720 clamp=2"),
            ("DanpungLane", aa, "aatouch v=1 seq=5 kind=sum count=37 min_x=150 max_x=1905 min_y=300 max_y=1050 rail_hits=1"),
            ("DanpungLane", stock, "stockrestore v=1 seq=1 why=1 tbt=2 type=8 head=90 n=4 age=12"),
            ("DanpungLane", "src=stocknavi ", "stockrestore v=1 seq=2 why=2 tbt=3 type=-1 head=0 n=0 age=-1"),
        ];
        detail.sec = Some(arr(stamp.as_bytes()));
        detail.tokens = 0;
        detail.iap = 0;
        for (tag, envelope, message) in rows {
            let raw = format!("{stamp} 19 22 I {tag}: {envelope}{message}");
            basic.feed_line(raw.as_bytes()).unwrap();
            detail.feed_line(raw.as_bytes()).unwrap();
        }
        for tainted in [
            format!("{stamp} 19 22 I TccCarPlay: ### {admit} peer=CANARY"),
            format!("{stamp} 19 22 I DanpungLane: {stock}stockrestore v=1 seq=3 road=CANARY"),
        ] {
            basic.feed_line(tainted.as_bytes()).unwrap();
            detail.feed_line(tainted.as_bytes()).unwrap();
        }
        assert_eq!(detail.c[RATE_DROPPED].v, 0);
        assert_eq!(basic.finish(None), 0);
        assert_eq!(detail.finish(None), 0);
        for file in ["events.txt", "navlog.txt", "detail.txt"] {
            let contents = fs::read_to_string(dir.join(file)).unwrap();
            assert!(!contents.contains("CANARY"));
            for (_, _, message) in rows {
                let expected = rows.iter().filter(|(_, _, m)| *m == message).count();
                let saved: Vec<_> = contents.lines().filter(|l| l.ends_with(message)).collect();
                assert_eq!(saved.len(), expected, "{file}: {message}\n{contents}");
                for line in saved {
                    assert_eq!(export_line(file, line.as_bytes()), line.as_bytes(), "{file}: {message}");
                }
            }
        }
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn scanners_match_glob() {
        const P: [(S, S); 6] = [
            (b"[0-9A-Fa-f][0-9A-Fa-f][:_-]*([0-9A-Fa-f:_-])[*]*([0-9A-Fa-f*:_-])", b"<MAC>"),
            (b"*([0-9A-Fa-f*:_-])[*][*][:_-][0-9A-Fa-f*][0-9A-Fa-f*][:_-]*([0-9A-Fa-f*:_-])", b"<MAC>"),
            (b"[0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]*([0-9A-Fa-f])", b"<HEX>"),
            (b"0[xX][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]*([0-9A-Fa-f])", b"0x<ID>"),
            (b"[fF][eE]80:*([0-9A-Fa-f:.])", b"<IPV6LL>"),
            (b"[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*([0-9])", b"<NUM>"),
        ];
        let ms: [M; 6] = [m_pmac, m_pmac2, m_hex16, m_x12, m_ll6, m_d9];
        let cases: [&[u8]; 12] = [
            b"aa:bb:cc:dd:ee:ff",
            b"x=AB:C*:**:**",
            b"AB:12:**:**:**:9F,",
            b"**:A*:**:**",
            b"q**:a*:*",
            b"0x1234567890ABCDEFz",
            b"fe80::1%wlan0:5000",
            b"1234567890123abc",
            b"0123456789abcdef0123",
            b"ab-cd_ef:01:23:45",
            b"*ab:*",
            b"z:**:ab:x",
        ];
        for c in cases {
            for (m, (p, r)) in ms.iter().zip(P) {
                assert_eq!(rep(c, r, *m), replace_all(c, p, r), "{:?} {:?}", String::from_utf8_lossy(c), String::from_utf8_lossy(p));
            }
        }
    }

    #[test]
    fn values() {
        assert_eq!(mask_value(b"\"ABC123\",").as_deref(), Some(&b"\"<SERIAL>\","[..]));
        assert_eq!(mask_value(b"true,"), None);
        assert_eq!(mask_value(b"trueX"), Some(b"<SERIAL>".to_vec()));
        assert_eq!(mask_value(b"<x>"), None);
        assert_eq!(star_name(b"(Gala***)").as_deref(), Some(&b"(<NAME>)"[..]));
        assert_eq!(star_name(b"***x"), None);
        assert_eq!(sess_number(b" 007"), b"007");
        assert_eq!(sess_number(b"-123456"), b"-1");
        assert!(display_uint(b"65535", b"65535"));
        assert!(!display_uint(b"65536", b"65535"));
        assert!(!display_uint(b"01", b"65535"));
        assert_eq!(serial_key(b"x.serial_no=ab:serial=c", true), Some(21));
        assert_eq!(serial_key(b"serial=a\"serial=", false), Some(6));
        assert_eq!(nb(-2147483648).s(), b"-2147483648");
        assert_eq!(tri(b"false) or av off(true)", b") or av off("), Some((0, 1)));
        assert_eq!(tri(b"false) or av off(false)", b") or av off("), None);
    }

    #[test]
    fn diag_rows() {
        assert_eq!(
            diag(b"TccCarPlay", b"I", b" [AirPlay] ### danpung-appearance target=2 mode=1 setting=0 serial=5 status=-6735 ").as_deref(),
            Some(&b"### danpung-appearance target=2 mode=1 setting=0 serial=5 status=-6735"[..])
        );
        assert_eq!(
            diag(b"TccCarPlay", b"I", b"### danpung-appearance target=1 mode=0 setting=2 serial=7 status=0").as_deref(),
            Some(&b"### danpung-appearance target=1 mode=0 setting=2 serial=7 status=0"[..])
        );
        assert!(diag(b"TccCarPlay", b"I", b"### danpung-appearance target=4 mode=0 setting=2 serial=7 status=0").is_none());
        assert_eq!(
            diag(b"DanpungTheme", b"I", b"cpuisync v=1 seq=4 cmd=19 ui=1 map=1 pref=2").as_deref(),
            Some(&b"cpuisync v=1 seq=4 cmd=19 ui=1 map=1 pref=2"[..])
        );
        assert_eq!(
            diag(b"DanpungTheme", b"I", b"cpuisync v=1 seq=5 cmd=19 ui=0 map=0 pref=0").as_deref(),
            Some(&b"cpuisync v=1 seq=5 cmd=19 ui=0 map=0 pref=0"[..])
        );
        assert!(diag(b"DanpungTheme", b"I", b"cpuisync v=1 seq=5 cmd=19 ui=0 map=0 pref=3").is_none());
        assert!(diag(b"DanpungTheme", b"I", b"cpuisync v=1 seq=5 cmd=19 ui=0 map=0 x=1").is_none());
        assert!(diag(b"DanpungTheme", b"I", b"cpuisync v=1 seq=0 cmd=19 ui=1 map=99").is_none());
        assert!(diag(b"DanpungLane", b"I", b"aacompact v=1 seq=3 vid=800x480 reg=800x480 surf=1x2 dpi=160").is_some());
    }

    #[test]
    fn tainted_prefix_structured_probes_scrub_tag_and_preserve_body() {
        let probe = "climprobe v=1 abi=0x3fffffffffff backend=bcm_vr usm_opt=-9,-9,-9,-9 usm_st=-9,-9,-9,-9 bcm_opt=2,0,1,1 bcm_st=6,0,0,0 vr_opt=2,2 caps=0x1f last_wr=0,6,0x020b,0,6,180 fb=1";
        let dir = std::env::temp_dir().join(format!("dcore-detail-prefix-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let mut f = DetailFilter::open(&dir, &Start::default()).unwrap();
        for line in [
            format!("01-31 12:34:56.001 19 22 I Call010-8877-6655: {probe}"),
            format!("01-31 12:34:56.002 19 22 I Tag(202) 555-0144: {probe}"),
        ] {
            f.feed_line(line.as_bytes()).unwrap();
        }
        assert_eq!(f.finish(None), 0);
        let stored = fs::read_to_string(dir.join("detail.txt")).unwrap();
        assert!(stored.contains("Call<PHONE>: "));
        assert!(stored.contains("Tag<PHONE>: "));
        assert_eq!(stored.matches(probe).count(), 2);
        assert!(!stored.contains("010-8877-6655"));
        assert!(!stored.contains("555-0144"));
        fs::remove_dir_all(dir).unwrap();

        for (raw, want_prefix, forbidden) in [
            (format!("010-7391-8462: {probe}"), "<PHONE>: ", "010-7391-8462"),
            (format!("Call(202) 555-0100: {probe}"), "Call<PHONE>: ", "555-0100"),
        ] {
            let out = String::from_utf8(export_line("events.txt", raw.as_bytes()).into_owned()).unwrap();
            assert_eq!(out, format!("{want_prefix}{probe}"));
            assert!(!out.contains(forbidden));
        }
    }
}
