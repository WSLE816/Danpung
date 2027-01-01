// SPDX-License-Identifier: GPL-3.0-or-later
//! `기존 로거`의 두 필터 공용 함수와 mksh 확장 의미를 바이트 단위로 옮긴 기반 계층.
//!
//! 기기 mksh는 바이트 모드다. 길이·절단·비교는 모두 바이트 기준이며 `[[ a < b ]]`는 strcmp와 같은
//! 부호 없는 사전식 비교다. 산술은 R43과 같이 32비트로 감싼다.

use super::glob::gm;
use std::{
    fs,
    io::{Read, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
};

pub(crate) type B = Vec<u8>;

// ---------------------------------------------------------------- 바이트 도우미

// Most searches in the log filters are misses. With a size-optimized ARM
// build, comparing a dynamic slice at every offset calls memcmp repeatedly.
// Check two literal bytes before comparing the complete candidate.
pub(crate) fn find(h: &[u8], n: &[u8]) -> Option<usize> {
    match n {
        [] => Some(0),
        [c] => h.iter().position(|byte| byte == c),
        [a, b, ..] => h.windows(n.len()).position(|part| {
            matches!(part, [x, y, ..] if x == a && y == b && part == n)
        }),
    }
}

pub(crate) fn rfind(h: &[u8], n: &[u8]) -> Option<usize> {
    match n {
        [] => Some(h.len()),
        [c] => h.iter().rposition(|byte| byte == c),
        [a, b, ..] => h.windows(n.len()).rposition(|part| {
            matches!(part, [x, y, ..] if x == a && y == b && part == n)
        }),
    }
}

pub(crate) fn has(h: &[u8], n: &[u8]) -> bool {
    find(h, n).is_some()
}

/// `*a*b*`: a 뒤 어딘가에 b.
pub(crate) fn has2(h: &[u8], a: &[u8], b: &[u8]) -> bool {
    match find(h, a) {
        Some(i) => has(h.get(i + a.len()..).unwrap_or_default(), b),
        None => false,
    }
}

pub(crate) fn sw(h: &[u8], n: &[u8]) -> bool {
    h.starts_with(n)
}

pub(crate) fn ew(h: &[u8], n: &[u8]) -> bool {
    h.ends_with(n)
}

/// `${s%%lit*}`: 처음 lit 앞.
pub(crate) fn before<'a>(s: &'a [u8], lit: &[u8]) -> &'a [u8] {
    match find(s, lit) {
        Some(i) => s.get(..i).unwrap_or_default(),
        None => s,
    }
}

/// `${s#*lit}`: 처음 lit 뒤.
pub(crate) fn after<'a>(s: &'a [u8], lit: &[u8]) -> &'a [u8] {
    match find(s, lit) {
        Some(i) => s.get(i + lit.len()..).unwrap_or_default(),
        None => s,
    }
}

/// `${s%lit*}`: 마지막 lit 앞.
pub(crate) fn before_last<'a>(s: &'a [u8], lit: &[u8]) -> &'a [u8] {
    match rfind(s, lit) {
        Some(i) => s.get(..i).unwrap_or_default(),
        None => s,
    }
}

/// `${s##*lit}`: 마지막 lit 뒤.
pub(crate) fn after_last<'a>(s: &'a [u8], lit: &[u8]) -> &'a [u8] {
    match rfind(s, lit) {
        Some(i) => s.get(i + lit.len()..).unwrap_or_default(),
        None => s,
    }
}

/// `${s#lit}`.
pub(crate) fn chop<'a>(s: &'a [u8], lit: &[u8]) -> &'a [u8] {
    s.strip_prefix(lit).unwrap_or(s)
}

/// `${s%lit}`.
pub(crate) fn chop_end<'a>(s: &'a [u8], lit: &[u8]) -> &'a [u8] {
    s.strip_suffix(lit).unwrap_or(s)
}

pub(crate) fn blank(c: u8) -> bool {
    c == b' ' || c == b'\t'
}

/// `${s##+([ $'\t'])}`.
pub(crate) fn trim_start(s: &[u8]) -> &[u8] {
    let n = s.iter().take_while(|&&c| blank(c)).count();
    s.get(n..).unwrap_or_default()
}

/// `${s%%+([ $'\t'])}`.
pub(crate) fn trim_end(s: &[u8]) -> &[u8] {
    let n = s.iter().rev().take_while(|&&c| blank(c)).count();
    s.get(..s.len() - n).unwrap_or_default()
}

/// 기본 IFS(공백·탭·줄바꿈) 단어 분리. `set -f` 아래 `set -- $s`.
pub(super) fn tokens(s: &[u8]) -> impl Iterator<Item = &[u8]> + Clone {
    s.split(|&c| matches!(c, b' ' | b'\t' | b'\n')).filter(|w| !w.is_empty())
}

/// Fixed-width headers never need a heap allocation, even if an invalid
/// input contains thousands of extra tokens. Preserve the shell's IFS.
pub(super) fn exact_words<const N: usize>(s: &[u8]) -> Option<[&[u8]; N]> {
    let mut fields = [b"".as_slice(); N];
    let mut it = tokens(s);
    for word in &mut fields {
        *word = it.next()?;
    }
    it.next().is_none().then_some(fields)
}

pub(crate) fn words(s: &[u8]) -> Vec<&[u8]> {
    tokens(s).collect()
}

/// `set -- $s; [ "$*" = "$s" ]`. The empty list is canonical. Nonempty
/// records need exactly one ASCII space between tokens and none at the ends.
pub(crate) fn canon(s: &[u8]) -> bool {
    let mut space = true;
    for &byte in s {
        match byte {
            b'\t' | b'\n' => return false,
            b' ' if space => return false,
            _ => space = byte == b' ',
        }
    }
    s.is_empty() || !space
}

pub(crate) fn cat(parts: &[&[u8]]) -> B {
    let mut out = Vec::with_capacity(parts.iter().map(|p| p.len()).sum());
    for p in parts {
        out.extend_from_slice(p);
    }
    out
}

pub(crate) fn lower(s: &[u8]) -> B {
    s.to_ascii_lowercase()
}

// Avoid making a second copy of a lowercase numeric diagnostic. Network
// masking always receives lowercase ASCII, including mixed-case input.
pub(super) fn folded(s: &[u8]) -> std::borrow::Cow<'_, [u8]> {
    if s.iter().any(u8::is_ascii_uppercase) {
        std::borrow::Cow::Owned(s.to_ascii_lowercase())
    } else {
        std::borrow::Cow::Borrowed(s)
    }
}

pub(crate) fn upper(s: &[u8]) -> B {
    s.to_ascii_uppercase()
}

/// 비어 있지 않은 숫자열.
pub(crate) fn digits(s: &[u8]) -> bool {
    !s.is_empty() && s.iter().all(u8::is_ascii_digit)
}

/// mksh 32비트 산술로 읽은 10진 문자열(선택적 `-`). 검증된 입력에만 쓴다.
pub(crate) fn num(s: &[u8]) -> i32 {
    let (neg, d) = match s.strip_prefix(b"-") {
        Some(rest) => (true, rest),
        None => (false, s),
    };
    let mut v: u32 = 0;
    for &c in d {
        if !c.is_ascii_digit() {
            break;
        }
        v = v.wrapping_mul(10).wrapping_add(u32::from(c - b'0'));
    }
    let v = v as i32;
    if neg { v.wrapping_neg() } else { v }
}

pub(crate) fn put(out: &mut B, n: i32) {
    // Ten decimal digits cover i32::MIN. Append the sign directly.
    if n < 0 {out.push(b'-');}
    let mut digits = [0u8;10];
    let mut used = 0;
    let mut value = n.unsigned_abs();
    for slot in digits.iter_mut().rev() {
        *slot = b'0' + (value % 10) as u8;
        used += 1;
        value /= 10;
        if value == 0 { break; }
    }
    out.extend_from_slice(digits.get(digits.len() - used..).unwrap_or_default());
}

pub(crate) fn nb(n: i32) -> B {
    let mut o = B::new();
    put(&mut o, n);
    o
}

// ---------------------------------------------------------------- 숫자 문법

/// logfilter `diag_int`.
pub(crate) fn diag_int(n: &[u8], lo: i32, hi: i32) -> bool {
    if n == b"-1" {
        return lo <= -1;
    }
    let d = chop(n, b"-");
    if !digits(d) || (d.len() > 1 && d.first() == Some(&b'0')) || d.len() >= 9 {
        return false;
    }
    n == d && (lo..=hi).contains(&num(n))
}

/// logfilter `ranged`.
pub(crate) fn ranged(n: &[u8], lo: i32, hi: i32) -> bool {
    let d = chop(n, b"-");
    if !digits(d) || (d.len() > 1 && d.first() == Some(&b'0')) || d.len() >= 11 {
        return false;
    }
    if d.len() == 10 && d > &b"2147483647"[..] {
        return false;
    }
    n != b"-0" && (lo..=hi).contains(&num(n))
}

/// 기존 로거 `ll_cp_link_int_ok`.
pub(crate) fn cp_link_int_ok(v: &[u8], signed: bool) -> bool {
    let mut d = v;
    let mut limit: &[u8] = b"2147483647";
    if signed && sw(v, b"-") {
        d = chop(v, b"-");
        limit = b"2147483648";
        if d == b"0" {
            return false;
        }
    }
    if !digits(d) || (d.len() > 1 && d.first() == Some(&b'0')) || d.len() >= 11 {
        return false;
    }
    d.len() < 10 || d <= limit
}

/// logfilter `fixed_fields`: `key:lo:hi` 표를 그대로 해석한다.
pub(crate) fn fixed_fields(spec: &[u8], text: &[u8]) -> bool {
    if !canon(text) {
        return false;
    }
    let mut it = tokens(text);
    for f in tokens(spec) {
        let Some(tok) = it.next() else { return false };
        if before(tok, b"=") != before(f, b":") {
            return false;
        }
        let range = after(f, b":");
        if !ranged(after(tok, b"="), num(before_last(range, b":")), num(after(range, b":"))) {
            return false;
        }
    }
    it.next().is_none()
}

/// `[0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9]`.
pub(crate) fn wall_shape(s: &[u8]) -> bool {
    s.len() == 14 && day_shape(s.get(..5).unwrap_or_default()) && s.get(5) == Some(&b' ') && clock_shape(s.get(6..).unwrap_or_default())
}

/// `[0-1][0-9]-[0-3][0-9]`.
pub(crate) fn day_shape(s: &[u8]) -> bool {
    matches!(s, [b'0'..=b'1', b'0'..=b'9', b'-', b'0'..=b'3', b'0'..=b'9'])
}

/// `[0-2][0-9]:[0-5][0-9]:[0-5][0-9]`.
pub(crate) fn clock_shape(s: &[u8]) -> bool {
    matches!(s, [b'0'..=b'2', b'0'..=b'9', b':', b'0'..=b'5', b'0'..=b'9', b':', b'0'..=b'5', b'0'..=b'9'])
}

/// `[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9]`.
pub(crate) fn clock_ms_shape(s: &[u8]) -> bool {
    s.len() == 12 && clock_shape(s.get(..8).unwrap_or_default()) && s.get(8) == Some(&b'.') && s.get(9..).is_some_and(|t| t.iter().all(u8::is_ascii_digit))
}

/// `MM-DD HH:MM:SS.mmm`.
pub(crate) fn stamp_shape(s: &[u8]) -> bool {
    s.len() == 18 && day_shape(s.get(..5).unwrap_or_default()) && s.get(5) == Some(&b' ') && clock_ms_shape(s.get(6..).unwrap_or_default())
}

/// `"$day "[0-2][0-9]:[0-5][0-9]:[0-5][0-9]`.
fn wall_on(s: &[u8], day: &[u8]) -> bool {
    s.len() == day.len() + 9 && sw(s, day) && s.get(day.len()) == Some(&b' ') && clock_shape(s.get(day.len() + 1..).unwrap_or_default())
}

/// `10#${s:a:n}`: 부분 문자열의 10진 값(숫자가 아니면 0).
pub(crate) fn sub_num(s: &[u8], a: usize, n: usize) -> i32 {
    let end = (a + n).min(s.len());
    num(s.get(a.min(end)..end).unwrap_or_default())
}

/// 시각의 초(`HH:MM:SS...`).
pub(crate) fn clock_secs(clock: &[u8]) -> i32 {
    sub_num(clock, 0, 2) * 3600 + sub_num(clock, 3, 2) * 60 + sub_num(clock, 6, 2)
}

/// 기존 로거 `ll_nav_millis`.
pub(crate) fn millis(stamp: &[u8]) -> i32 {
    (sub_num(stamp, 6, 2) * 3600 + sub_num(stamp, 9, 2) * 60 + sub_num(stamp, 12, 2)) * 1000 + sub_num(stamp, 15, 3)
}

/// 기존 로거 `ll_stamp_before`.
pub(crate) fn stamp_before(a: &[u8], b: &[u8]) -> bool {
    let (x, y) = (a.get(..5.min(a.len())).unwrap_or_default(), b.get(..5.min(b.len())).unwrap_or_default());
    let dec = |s: &[u8]| matches!(s, [b'1', b'2', b'-', b'3', b'0'..=b'1']);
    let jan = |s: &[u8]| matches!(s, [b'0', b'1', b'-', b'0', b'1'..=b'2']);
    if dec(x) && jan(y) {
        return true;
    }
    if jan(x) && dec(y) {
        return false;
    }
    a < b
}

// ---------------------------------------------------------------- 파일 · 시각 · 가동 시간

pub(crate) fn root(abs: &str) -> PathBuf {
    crate::path(abs)
}

pub(crate) fn is_link(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok_and(|m| m.file_type().is_symlink())
}

/// `[ -e p ]`(링크는 따라간다).
pub(crate) fn exists(p: &Path) -> bool {
    fs::metadata(p).is_ok()
}

pub(crate) fn is_file(p: &Path) -> bool {
    fs::metadata(p).is_ok_and(|m| m.is_file())
}

pub(crate) fn is_dir(p: &Path) -> bool {
    fs::metadata(p).is_ok_and(|m| m.is_dir())
}

/// `print -r -- "$x" >> p`.
pub(crate) fn append_line(p: &Path, x: &[u8]) -> bool {
    let Ok(mut f) = fs::OpenOptions::new().append(true).create(true).mode(0o666).open(p) else {
        return false;
    };
    let mut buf = B::with_capacity(x.len() + 1);
    buf.extend_from_slice(x);
    buf.push(b'\n');
    f.write_all(&buf).is_ok()
}

/// `print -r -- "$x" > p`(빈 문자열 대신 `print -n`이면 `nl=false`).
pub(crate) fn write_file(p: &Path, x: &[u8], nl: bool) -> bool {
    let Ok(mut f) = fs::OpenOptions::new().write(true).create(true).truncate(true).mode(0o666).open(p) else {
        return false;
    };
    if !nl && x.is_empty() {
        return true;
    }
    let mut buf = B::with_capacity(x.len() + 1);
    buf.extend_from_slice(x);
    if nl {
        buf.push(b'\n');
    }
    f.write_all(&buf).is_ok()
}

/// `mv a b`: b가 디렉터리면 toolbox처럼 그 안으로 옮긴다.
pub(crate) fn mv(a: &Path, b: &Path) -> bool {
    let dest = match (is_dir(b), a.file_name()) {
        (true, Some(n)) => b.join(n),
        _ => b.to_path_buf(),
    };
    fs::rename(a, dest).is_ok()
}

/// `print -r -- "$x" > tmp && mv tmp p`.
pub(crate) fn write_atomic(tmp: &Path, p: &Path, x: &[u8]) -> bool {
    write_file(tmp, x, true) && mv(tmp, p)
}

/// `IFS= read -r v < p`: 첫 줄(줄바꿈 없이 끝나면 실패).
pub(crate) fn read_first_line(p: &Path) -> Option<B> {
    let mut data = B::new();
    fs::File::open(p).ok()?.take(4096).read_to_end(&mut data).ok()?;
    let end = data.iter().position(|&c| c == b'\n')?;
    let mut line = data;
    line.truncate(end);
    line.retain(|&c| c != 0);
    Some(line)
}

/// `read -r a _rest < /proc/uptime`의 a.
pub(crate) fn uptime_raw() -> Option<B> {
    let line = read_first_line(&root("/proc/uptime"))?;
    let first = tokens(&line).next().unwrap_or_default();
    Some(first.to_vec())
}

/// logfilter `live_up` · `crash_sync` · `bt_uptime`의 정수 초. 숫자가 아니면 None.
pub(crate) fn uptime_secs() -> Option<i32> {
    let raw = uptime_raw()?;
    let s = before(&raw, b".");
    digits(s).then(|| num(s))
}

/// 기존 로거 `ll_uptime_cs`.
pub(crate) struct UpCs {
    pub raw: B,
    pub up: B,
    pub cc: i32,
}

pub(crate) fn uptime_cs() -> Option<UpCs> {
    let raw = uptime_raw()?;
    let up = before(&raw, b".").to_vec();
    let mut frac = after(&raw, b".").to_vec();
    frac.extend_from_slice(b"00");
    let cc = frac.get(..2).unwrap_or_default().to_vec();
    let mut check = up.clone();
    check.push(b':');
    check.extend_from_slice(&cc);
    if up.is_empty() || cc.is_empty() || !check.iter().all(|&c| c.is_ascii_digit() || c == b':') {
        return None;
    }
    Some(UpCs { cc: num(&cc), raw, up })
}

/// `date '+%m-%d %H:%M:%S'`(실패하면 빈 값). 격리 시험 루트에서는 `DANPUNG_LOGD_DATE`.
pub(crate) fn wall_now() -> B {
    if std::env::var_os("DANPUNG_ROOT").is_some() {
        if let Some(v) = std::env::var_os("DANPUNG_LOGD_DATE") {
            use std::os::unix::ffi::OsStrExt;
            return v.as_bytes().to_vec();
        }
    }
    use std::sync::OnceLock;
    static ZONE: OnceLock<crate::sys::tz::Zone> = OnceLock::new();
    let zone = ZONE.get_or_init(crate::sys::tz::Zone::system);
    let Ok(now) = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH) else {
        return B::new();
    };
    let (day, clock) = zone.stamp(now.as_secs() as i32, now.subsec_nanos());
    let mut out = day.into_bytes();
    out.push(b' ');
    out.extend_from_slice(clock.as_bytes().get(..8).unwrap_or_default());
    out
}

/// `date '+%m-%d'`.
pub(crate) fn today() -> B {
    let mut w = wall_now();
    w.truncate(5);
    w
}

/// 기존 로거 `ll_read_boot`.
pub(crate) fn read_boot() -> Option<B> {
    let b = read_first_line(&root("/proc/sys/kernel/random/boot_id"))?;
    (b.len() == 36 && b.iter().all(|&c| c.is_ascii_hexdigit() || c == b'-')).then_some(b)
}

/// 기존 로거 `ll_pid_token`.
fn pid_token(pid: &[u8]) -> Option<B> {
    if !digits(pid) {
        return None;
    }
    let dir = cat(&[b"/proc/", pid]);
    let dir = PathBuf::from(String::from_utf8_lossy(&dir).into_owned());
    if !is_dir(&dir) {
        return None;
    }
    let stat = read_first_line(&dir.join("stat"))?;
    if before(&stat, b" ") != pid {
        return None;
    }
    let rest = after_last(&stat, b") ");
    if rest.len() == stat.len() {
        return None;
    }
    let w = words(rest);
    if w.len() < 20 || matches!(w.first().copied(), Some(b"Z" | b"X" | b"x")) {
        return None;
    }
    let t = *w.get(19)?;
    digits(t).then(|| t.to_vec())
}

/// 기존 로거 `ll_request_reattach`: `$LL_RUN/<file>`에 `BOOT DAY`를 원자 기록하고 logd에 USR1.
pub(crate) fn request_reattach(file: &str, day: &[u8]) -> bool {
    if std::env::var_os("DANPUNG_LOGD_SHADOW").is_some() {
        return false;
    }
    if !day_shape(day) {
        return false;
    }
    let run = root("/data/nemesis/danpung-log/run");
    let target = run.join(file);
    if !is_dir(&run) || is_link(&run) || is_link(&target) {
        return false;
    }
    let Some(boot) = read_boot() else { return false };
    let tmp = run.join(format!("{file}.tmp.{}", std::process::id()));
    if !write_atomic(&tmp, &target, &cat(&[&boot, b" ", day])) {
        let _ = fs::remove_file(&tmp);
        return false;
    }
    let pidfile = run.join("logd.pid");
    if is_file(&pidfile) && !is_link(&pidfile) {
        if let Some(line) = read_first_line(&pidfile) {
            let w = words(&line);
            if let [pid, token, b] = w.as_slice() {
                let Some(id @ 2..) = std::str::from_utf8(pid).ok().and_then(|s| s.parse::<i32>().ok()) else {
                    return true; // The request is published even without a live reader.
                };
                if digits(token) && *b == boot.as_slice() && pid_token(pid).as_deref() == Some(*token) {
                    extern "C" {
                        fn kill(pid: i32, sig: i32) -> i32;
                    }
                    // SAFETY: only signal one positive PID whose boot and start time still match.
                    unsafe { kill(id, 10) };
                }
            }
        }
    }
    true
}

// ---------------------------------------------------------------- 기동 게이트(epoch · skip)

/// 기존 로거 `ll_epoch_live`·`ll_skip_*`의 상태. 빈 문자열과 숫자의 구분이 의미를 가지므로 문자열로 둔다.
#[derive(Default)]
pub(crate) struct Gate {
    pub token: B,
    /// 두 번째 링(`system`) 토큰. 비어 있으면 셸과 같은 단일 토큰 동작이다.
    pub second: B,
    /// 링별 마커 통과 여부(main, system).
    seen: [bool; 2],
    pub left: i32,
    pub floor: B,
    e_check_up: B,
    e_check_day: B,
    e_today: B,
    e_now: B,
    e_now_up: B,
    pub e_wall_max: B,
    e_wall_up: B,
    e_live: i32,
    e_live_up: B,
    e_live_cc: i32,
    e_live_wall_s: Option<i32>,
    e_live_floor_cs: i32,
    pub e_saw_other: i32,
    e_rolled: i32,
    pub s_active: i32,
    pub s_stamp: B,
    pub s_left: i32,
    pub s_floor_day: B,
    s_wall_max: B,
    s_wall_up: B,
    s_now: B,
    s_now_up: B,
    s_live: i32,
    s_live_up: B,
    s_live_cc: i32,
    s_live_wall_s: Option<i32>,
    s_live_floor_cs: i32,
    s_saw_other: i32,
    s_rolled: i32,
    s_check_up: B,
    s_check_day: B,
    s_today: B,
}

fn wall_secs(w: &[u8]) -> Option<i32> {
    wall_shape(w).then(|| sub_num(w, 6, 2) * 3600 + sub_num(w, 9, 2) * 60 + sub_num(w, 12, 2))
}

impl Gate {
    /// 두 필터의 epoch 모드 시작부: 벽시계를 한 번 본다.
    pub(crate) fn epoch_start(&mut self) {
        self.e_wall_max = before_last(&self.floor, b".").to_vec();
        let now = wall_now();
        let day = before(&self.floor, b" ").to_vec();
        if wall_on(&now, &day) {
            if now > self.e_wall_max {
                self.e_wall_max = now;
            }
        } else if wall_shape(&now) {
            self.e_saw_other = 1;
        }
    }

    /// `_dt` 단조 시계 대 벽시계 비교. 되감김이면 true.
    fn clock_back(up: &UpCs, live_up: &[u8], live_cc: i32, live_wall: i32, floor_cs: i32, wall: i32) -> Option<bool> {
        let d_sec = num(&up.up) - num(live_up);
        if d_sec >= 90000 {
            return Some(true);
        }
        if d_sec >= 0 {
            let dt_mono = d_sec * 100 + up.cc - live_cc;
            let dt_wall = wall - live_wall;
            if dt_wall < 0 || dt_mono + floor_cs >= (dt_wall + 1) * 100 + 10 {
                return Some(true);
            }
        }
        None
    }

    fn floor_cs(stamp: &[u8]) -> i32 {
        sub_num(stamp, 15, 3) / 10
    }

    /// 커널 링을 분리해서 읽을 때 마커 뒤의 줄은 시각이 되감겨도 새 줄이다.
    /// 과거 기록은 재시작 하한이 있을 때만 복원하고 Live 부작용을 막는다.
    pub(crate) fn direct(&mut self, line: &[u8], stamp: &[u8], ring: usize, replay: Option<&mut Gate>, inclusive: bool) -> (u8, bool) {
        if has(line, b" DanpungLogEpoch: ") {
            return (self.epoch_ring(line, stamp, Some(ring)), false);
        }
        let day = before(stamp, b" ");
        if self.seen[ring] {
            if day == before(&self.floor, b" ") {
                return (0, true);
            }
            return (if day == today() { 2 } else { 1 }, true);
        }
        match replay {
            Some(g) => (g.skip_live(stamp, day, inclusive), false),
            None => (1, false),
        }
    }

    pub(crate) fn replay(skip: &[u8]) -> Option<[Gate; 2]> {
        let stamp = before(skip, b"|");
        if !stamp_shape(stamp) {
            return None;
        }
        let wall = wall_now();
        Some(std::array::from_fn(|_| {
            let mut gate = Gate {
                s_stamp: stamp.to_vec(),
                s_floor_day: before(stamp, b" ").to_vec(),
                ..Gate::default()
            };
            gate.skip_arm_startup(&wall);
            gate
        }))
    }

    pub(crate) fn admitted(&self) -> [bool; 2] { self.seen }

    pub(crate) fn inherit(&mut self, seen: [bool; 2]) {
        self.seen = seen;
        self.left = seen.iter().filter(|&&open| !open).count() as i32;
    }

    /// 기존 로거 `ll_epoch_live`: 0 통과, 1 건너뜀, 2 날짜 변경(재부착).
    pub(crate) fn epoch_live(&mut self, line: &[u8], stamp: &[u8]) -> u8 {
        self.epoch_ring(line, stamp, None)
    }

    /// `ring`이 주어지면(M8 직접 리더) 각 링은 자기 마커를 지난 뒤부터 통과 자격을 얻는다.
    pub(crate) fn epoch_ring(&mut self, line: &[u8], stamp: &[u8], ring: Option<usize>) -> u8 {
        if has(line, b" DanpungLogEpoch: ") {
            let w = words(before(line, b": "));
            let tok = after(line, b": ");
            let which = if tok == self.token.as_slice() {
                Some(0)
            } else if !self.second.is_empty() && tok == self.second.as_slice() {
                Some(1)
            } else {
                None
            };
            if let (6, Some(which)) = (w.len(), which) {
                if w[4] == b"I" && w[5] == b"DanpungLogEpoch" && self.left > 0 {
                    let pt = cat(&[w[2], b":", w[3]]);
                    let bad = pt.first() == Some(&b':') || pt.last() == Some(&b':') || pt.iter().any(|&c| !(c.is_ascii_digit() || c == b':'));
                    let fresh = self.second.is_empty() || !self.seen[which];
                    if !bad && fresh && ring.is_none_or(|r| r == which) {
                        let first = !self.seen[0] && !self.seen[1];
                        self.seen[which] = true;
                        self.left -= 1;
                        if self.left == 0 || (ring.is_some() && first) {
                            self.epoch_admit(w[0], w[1]);
                        }
                    }
                }
            }
            return 1;
        }
        match ring {
            Some(r) if !self.seen.get(r).copied().unwrap_or(false) => return 1,
            Some(_) => {}
            None if self.left != 0 => return 1,
            None => {}
        }
        let day = before(stamp, b" ").to_vec();
        let floor_day = before(&self.floor, b" ").to_vec();
        if day == floor_day {
            if self.e_rolled == 1 {
                self.e_live = 1;
                return 0;
            }
            if stamp > self.floor.as_slice() {
                if self.e_live == 0 {
                    self.e_live = 1;
                    self.e_now.clear();
                    self.e_now_up.clear();
                    self.e_wall_up.clear();
                    let wall = wall_now();
                    if let Some(up) = uptime_cs() {
                        self.e_live_up = up.up;
                        self.e_live_cc = up.cc;
                        self.e_wall_up = up.raw;
                    }
                    if wall_on(&wall, &day) {
                        if wall > self.e_wall_max {
                            self.e_wall_max = wall.clone();
                        }
                        if let Some(s) = wall_secs(&wall) {
                            self.e_live_wall_s = Some(s);
                        }
                        self.e_live_floor_cs = if wall.as_slice() == before_last(&self.floor, b".") { Self::floor_cs(&self.floor) } else { 0 };
                    } else if wall_shape(&wall) {
                        self.e_saw_other = 1;
                    }
                } else if self.e_wall_up != b"done" && !self.e_live_up.is_empty() {
                    if let Some(up) = uptime_cs() {
                        if num(&up.up) - num(&self.e_live_up) >= 3 {
                            self.e_wall_up = b"done".to_vec();
                        } else if up.raw != self.e_wall_up
                            && (up.up.as_slice() != before(&self.e_wall_up, b".") || stamp.get(..14.min(stamp.len())).unwrap_or_default() > self.e_wall_max.as_slice())
                        {
                            self.e_wall_up = up.raw;
                            let wall = wall_now();
                            if wall_on(&wall, &day) {
                                if wall > self.e_wall_max {
                                    self.e_wall_max = wall;
                                }
                            } else if wall_shape(&wall) {
                                self.e_saw_other = 1;
                            }
                        }
                    }
                }
                return 0;
            }
            let Some(up) = uptime_cs() else { return 1 };
            if up.raw != self.e_now_up {
                self.e_now_up = up.raw.clone();
                self.e_now = wall_now();
            }
            let now = self.e_now.clone();
            if wall_on(&now, &day) {
                if self.e_saw_other == 1 || cat(&[&now, b".999"]) < self.floor || now < self.e_wall_max {
                    self.e_rolled = 1;
                    self.e_live = 1;
                    return 0;
                }
                if now > self.e_wall_max {
                    self.e_wall_max = now.clone();
                }
                if self.e_live == 1 && !self.e_live_up.is_empty() {
                    if let (Some(lw), Some(ws)) = (self.e_live_wall_s, wall_secs(&now)) {
                        if Self::clock_back(&up, &self.e_live_up, self.e_live_cc, lw, self.e_live_floor_cs, ws) == Some(true) {
                            self.e_rolled = 1;
                            return 0;
                        }
                    }
                }
            } else if wall_shape(&now) {
                self.e_saw_other = 1;
            }
            return 1;
        }
        let Some(up) = uptime_cs() else { return 1 };
        if up.up != self.e_check_up || day != self.e_check_day {
            self.e_check_up = up.up;
            self.e_check_day = day.clone();
            self.e_today = today();
            if self.e_today.is_empty() {
                return 1;
            }
        }
        if day == self.e_today {
            2
        } else {
            1
        }
    }

    fn epoch_admit(&mut self, d1: &[u8], d2: &[u8]) {
        let floor_day = before(&self.floor, b" ").to_vec();
        self.e_live = 1;
        self.e_now.clear();
        self.e_now_up.clear();
        let wall = wall_now();
        if let Some(up) = uptime_cs() {
            self.e_live_up = up.up;
            self.e_live_cc = up.cc;
            self.e_wall_up = up.raw;
        }
        let at = cat(&[d1, b" ", d2]);
        if at.len() == floor_day.len() + 13 && sw(&at, &floor_day) && at.get(floor_day.len()) == Some(&b' ') && clock_ms_shape(at.get(floor_day.len() + 1..).unwrap_or_default()) {
            let floor_ms = cat(&[before_last(&self.floor, b"."), b".000"]);
            if at < floor_ms {
                self.e_rolled = 1;
            }
        }
        if wall_on(&wall, &floor_day) {
            if self.e_saw_other == 1 || cat(&[&wall, b".999"]) < self.floor || wall < self.e_wall_max {
                self.e_rolled = 1;
            }
            if wall > self.e_wall_max {
                self.e_wall_max = wall.clone();
            }
            if let Some(s) = wall_secs(&wall) {
                self.e_live_wall_s = Some(s);
            }
            self.e_live_floor_cs = if wall.as_slice() == before_last(&self.floor, b".") { Self::floor_cs(&self.floor) } else { 0 };
        } else if wall_shape(&wall) {
            self.e_saw_other = 1;
        }
    }

    /// 기존 로거 `ll_skip_arm_startup`.
    pub(crate) fn skip_arm_startup(&mut self, wall: &[u8]) {
        let day = self.s_floor_day.clone();
        if wall_on(wall, &day) {
            self.s_wall_max = wall.to_vec();
            if cat(&[wall, b".999"]) < self.s_stamp {
                self.s_rolled = 1;
                self.s_live = 1;
                return;
            }
            self.s_active = 1;
            self.s_live = 1;
            if let Some(up) = uptime_cs() {
                self.s_live_up = up.up;
                self.s_live_cc = up.cc;
                self.s_wall_up = up.raw;
            }
            if let Some(s) = wall_secs(wall) {
                self.s_live_wall_s = Some(s);
            }
            self.s_live_floor_cs = if wall == before_last(&self.s_stamp, b".") { Self::floor_cs(&self.s_stamp) } else { 0 };
        } else if wall_shape(wall) {
            self.s_wall_max = wall.to_vec();
            self.s_active = 1;
            self.s_live = 1;
            self.s_saw_other = 1;
            if let Some(up) = uptime_cs() {
                self.s_live_up = up.up;
                self.s_live_cc = up.cc;
                self.s_wall_up = up.raw;
            }
        }
    }

    fn s_max_on(&self, day: &[u8]) -> bool {
        before(&self.s_wall_max, b" ") == day
    }

    /// `[ -z max ] || { max_day == day && w > max; }`.
    fn s_raise(&mut self, w: &[u8], day: &[u8]) {
        if self.s_wall_max.is_empty() || (self.s_max_on(day) && w > self.s_wall_max.as_slice()) {
            self.s_wall_max = w.to_vec();
        }
    }

    /// 기존 로거 `ll_skip_live`: 0 통과, 1 건너뜀, 2 날짜 변경, 3 같은 스탬프(SKIP_ACTIVE).
    pub(crate) fn skip_live(&mut self, stamp: &[u8], day: &[u8], inc: bool) -> u8 {
        if day != self.s_floor_day.as_slice() {
            let Some(up) = uptime_cs() else { return 1 };
            if up.up != self.s_check_up || day != self.s_check_day.as_slice() {
                self.s_check_up = up.up;
                self.s_check_day = day.to_vec();
                self.s_today = today();
                if self.s_today.is_empty() {
                    return 1;
                }
            }
            return if day == self.s_today.as_slice() { 2 } else { 1 };
        }
        if self.s_rolled == 1 {
            self.s_active = 0;
            self.s_live = 1;
            return 0;
        }
        if stamp > self.s_stamp.as_slice() || (inc && stamp == self.s_stamp.as_slice()) {
            self.s_active = 0;
            if self.s_live == 0 {
                self.s_live = 1;
                self.s_now.clear();
                self.s_now_up.clear();
                self.s_wall_up.clear();
                let wall = wall_now();
                if let Some(up) = uptime_cs() {
                    self.s_live_up = up.up;
                    self.s_live_cc = up.cc;
                    self.s_wall_up = up.raw;
                }
                if wall_on(&wall, day) {
                    self.s_raise(&wall, day);
                    if let Some(s) = wall_secs(&wall) {
                        self.s_live_wall_s = Some(s);
                    }
                    self.s_live_floor_cs = if wall.as_slice() == before_last(&self.s_stamp, b".") { Self::floor_cs(&self.s_stamp) } else { 0 };
                } else if wall_shape(&wall) {
                    self.s_saw_other = 1;
                }
            } else if self.s_wall_up != b"done" && !self.s_live_up.is_empty() {
                if let Some(up) = uptime_cs() {
                    if num(&up.up) - num(&self.s_live_up) >= 3 {
                        self.s_wall_up = b"done".to_vec();
                    } else if up.raw != self.s_wall_up
                        && (up.up.as_slice() != before(&self.s_wall_up, b".")
                            || (self.s_max_on(day) && stamp.get(..14.min(stamp.len())).unwrap_or_default() > self.s_wall_max.as_slice()))
                    {
                        self.s_wall_up = up.raw;
                        let wall = wall_now();
                        if wall_on(&wall, day) {
                            self.s_raise(&wall, day);
                        } else if wall_shape(&wall) {
                            self.s_saw_other = 1;
                        }
                    }
                }
            }
            return 0;
        }
        let Some(up) = uptime_cs() else { return 1 };
        if up.raw != self.s_now_up {
            self.s_now_up = up.raw.clone();
            self.s_now = wall_now();
        }
        let now = self.s_now.clone();
        if wall_on(&now, day) {
            if self.s_saw_other == 1
                || cat(&[&now, b".999"]) < self.s_stamp
                || (!self.s_wall_max.is_empty() && self.s_max_on(day) && now < self.s_wall_max)
            {
                self.s_rolled = 1;
                self.s_active = 0;
                self.s_live = 1;
                return 0;
            }
            self.s_raise(&now, day);
            if self.s_live == 1 && !self.s_live_up.is_empty() {
                if let (Some(lw), Some(ws)) = (self.s_live_wall_s, wall_secs(&now)) {
                    if Self::clock_back(&up, &self.s_live_up, self.s_live_cc, lw, self.s_live_floor_cs, ws) == Some(true) {
                        self.s_rolled = 1;
                        self.s_active = 0;
                        return 0;
                    }
                }
            }
        } else if wall_shape(&now) {
            self.s_saw_other = 1;
        }
        if stamp == self.s_stamp.as_slice() && self.s_active == 1 {
            return 3;
        }
        1
    }
}

// ---------------------------------------------------------------- CarPlay 링크 · BT 가드 · 안내음

pub(crate) const CP_LINK_V1: &[u8] = b"v gen ka_prof ka_err lp_neg first_end end_err scr_phase scr_exp scr_got scr_err grace_try grace_ok grace_fail grace_cancel dt_scr_end_ms dt_rtsp_ms dt_aud_ms dt_scr_ms";
pub(crate) const CP_LINK_V2X: &[u8] = b"real_end real_end_err bg_td_cnt last_scr_phase last_scr_exp last_scr_got last_scr_err dt_http_ms dt_ka3_ms";

/// 기존 로거 `ll_cp_link_fields_ok`.
fn cp_link_fields_ok(line: &[u8]) -> bool {
    let (count, max, v2) = if sw(line, b"v=1 ") {
        (19, 512, false)
    } else if sw(line, b"v=2 ") {
        (28, 768, true)
    } else {
        return false;
    };
    if line.len() > max {
        return false;
    }
    if !canon(line) {
        return false;
    }
    let mut fields = line.split(|&c| c == b' ');
    let extra: &[u8] = if v2 { CP_LINK_V2X } else { b"" };
    let mut seen = 0;
    for k in tokens(CP_LINK_V1).chain(tokens(extra)) {
        let Some(v) = fields.next().and_then(|tok| tok.strip_prefix(k)?.strip_prefix(b"=")) else {
            return false;
        };
        seen += 1;
        match k {
            b"v" => continue,
            part if part == b"ka_prof" || part == b"real_end" => {
                if matches!(v, [b'0'..=b'3']) {
                    continue;
                }
                return false;
            }
            part if part == b"lp_neg" => {
                if matches!(v, [b'0'..=b'1']) {
                    continue;
                }
                return false;
            }
            part if part == b"first_end" => {
                if matches!(v, [b'0'..=b'4']) {
                    continue;
                }
                return false;
            }
            part if part == b"scr_phase" || part == b"last_scr_phase" => {
                if matches!(v, [b'0'..=b'5']) {
                    continue;
                }
                return false;
            }
            b"gen" => {
                if v == b"0" {
                    return false;
                }
            }
            _ if ew(k, b"_err") => {
                if !cp_link_int_ok(v, true) {
                    return false;
                }
                continue;
            }
            _ if sw(k, b"dt_") && v == b"-1" => {
                continue;
            }
            _ => {}
        }
        if !cp_link_int_ok(v, false) {
            return false;
        }
    }
    seen == count && fields.next().is_none()
}

/// 기존 로거 `ll_cp_link_message`: 검증된 본문(`LL_CP_LINK_MESSAGE`).
pub(crate) fn cp_link_message(msg: &[u8]) -> Option<B> {
    let m = trim_start(msg);
    let m = chop(m, b"[AirPlay] ");
    if !sw(m, b"danpung-cp-link ") {
        return None;
    }
    let m = trim_end(chop(m, b"danpung-cp-link "));
    cp_link_fields_ok(m).then(|| m.to_vec())
}

/// 기존 로거 `ll_cp_link_event`: (CPL_EVENT, CPL_VALUE).
pub(crate) fn cp_link_event(tag: &[u8], msg: &[u8]) -> Option<(i32, i32)> {
    let b = lower(msg);
    let ka = |x: &[u8]| -> bool { has2(&b, b"keep alive", x) || has2(&b, b"keep-alive", x) || has2(&b, b"keepalive", x) };
    let ka_after = |x: &[u8]| -> bool { has2(&b, x, b"keep alive") || has2(&b, x, b"keep-alive") || has2(&b, x, b"keepalive") };
    match tag {
        part if part == b"CarPlayService" => match b.as_slice() {
            part if part == b"[ carplayservice ] onscreentimeout()" => Some((1, 0)),
            part if part == b"[ carplayservice ] onscreenstopped()" => Some((2, 0)),
            part if part == b"[ carplayservice ] onscreenstarted()" => Some((3, 0)),
            _ => None,
        },
        part if part == b"TccCarPlay" || part == b"CarPlay_" => {
            if has(&b, b"airplay session ended:") {
                if !has2(&b, b"airplay session ended:", b"reason=") {
                    return None;
                }
                let n = after(&b, b"reason=");
                return cp_link_int_ok(n, true).then(|| (20, num(n)));
            }
            if ew(&b, b"### failure: -6722") || has(&b, b"### failure: -6722 ") || has(&b, b"### failure: -6722\t") {
                return Some((19, 6722));
            }
            if has(&b, b"[airplay] teardown ")
                || has(&b, b"recv teardown ")
                || has(&b, b"received teardown")
                || has(&b, b"rtsp request: teardown ")
                || has(&b, b"rtsp request teardown ")
                || has2(&b, b"] teardown ", b"rtsp/")
            {
                return Some((12, 0));
            }
            if has(&b, b"screen stream timeout - len") {
                return Some((4, 0));
            }
            if has(&b, b"screen stream timeout - body") {
                return Some((5, 0));
            }
            if has(&b, b"sender went dead. stopping.") {
                return Some((6, 0));
            }
            if ka(b"timeout") || ka(b"timed out") {
                return Some((9, 0));
            }
            if ka(b"fail") {
                return Some((16, 0));
            }
            if ka(b"start") || ka_after(b"start") {
                return Some((7, 0));
            }
            if has(&b, b"keep alive thread exit") || has(&b, b"keep alive finalized") || ka(b"stop") || ka_after(b"stop") {
                return Some((8, 0));
            }
            if has2(&b, b"idle timeout after ", b" seconds with no audio") {
                let n = before(after_last(&b, b"idle timeout after "), b" seconds with no audio");
                if !digits(n) || n.len() > 5 {
                    return None;
                }
                return Some((10, num(n)));
            }
            if has(&b, b"closing  connection from ") || has(&b, b"control socket closed") || has(&b, b"connection reset by peer") || has(&b, b"broken pipe") {
                return Some((11, 0));
            }
            None
        }
        part if part == b"hostapd" || part == b"WifiMonitor" || part == b"wpa_supplicant" => {
            let j = cat(&[tag, b"/", &b]);
            if tag == b"hostapd" && has(&b, b"disconnected due to excessive missing acks") {
                Some((17, 0))
            } else if tag == b"hostapd" && has(&b, b"disassociated due to inactivity") {
                Some((18, 0))
            } else if has(&j, b"ap-sta-disconnected") || has(&j, b"ctrl-event-disconnected") {
                Some((13, 0))
            } else if has(&j, b"ap-sta-connected") || has(&j, b"ctrl-event-connected") {
                Some((14, 0))
            } else if has(&j, b"ap-disabled") {
                Some((15, 0))
            } else {
                None
            }
        }
        _ => None,
    }
}

/// 기존 로거 `ll_bt_guard_event`.
pub(crate) fn bt_guard_event(msg: &[u8]) -> Option<i32> {
    Some(match msg {
        part if part == b"skip cp 0x834 during wpp/android connect" => 1,
        part if part == b"skip 2nd bt auto-connect during aa" => 2,
        part if part == b"skip auto cp spp open during aa" => 3,
        part if part == b"skip bond cp spp open during aa" => 4,
        part if part == b"stop 0xb8a retry cap while btcm disconnecting" => 5,
        part if part == b"defer 0xb8a while btcm busy or hfp disconnecting" => 6,
        part if part == b"relisten ended listener cleared" => 7,
        part if part == b"spp connect armed 0xb8a for queued iS disconnect" => 8,
        part if part == b"spp connect retriggered hfp for connected android" => 9,
        _ => return None,
    })
}

/// 기존 로거 `ll_audio_callback_type`: `LL_AUDIO_TYPE`.
pub(crate) fn audio_callback_type(body: &[u8]) -> Option<i32> {
    let t = before(after(body, b"streamType("), b")");
    if !matches!(t, b"100" | b"101" | b"102") {
        return None;
    }
    if sw(body, b"[ CarPlayService ] onAudioStreamStop() : streamType(") {
        if body != cat(&[b"[ CarPlayService ] onAudioStreamStop() : streamType(", t, b")"]).as_slice() {
            return None;
        }
    } else if sw(body, b"[ CarPlayService ] onAudioStreamStart() : streamType(") {
        let tail = after(body, b") audioType(");
        let kind = before(tail, b")");
        let hz = chop_end(after(tail, b") sampleRate("), b")");
        if !matches!(kind, [b'0'..=b'5']) || !matches!(hz, b"8000" | b"16000" | b"24000" | b"32000" | b"44100" | b"48000") {
            return None;
        }
        let want = cat(&[b"[ CarPlayService ] onAudioStreamStart() : streamType(", t, b") audioType(", kind, b") sampleRate(", hz, b")"]);
        if body != want.as_slice() {
            return None;
        }
    } else {
        return None;
    }
    Some(num(t))
}

/// 기존 로거 `ll_nav_*` 상태(두 필터가 각자 하나씩 가진다).
pub(crate) struct Nav {
    pub emit: bool,
    pub active: i32,
    pub gen: i32,
    retired: B,
    pub sender: B,
    transport: B,
    mode: i32,
    policy: i32,
    wake: i32,
    codec: i32,
    hz: i32,
    ch: i32,
    starts: i32,
    rebuf: i32,
    grace: i32,
    retry0: i32,
    retry1: i32,
    first: i32,
    min: i32,
    max: i32,
    worker: B,
    native_rebuf: i32,
    part: i32,
    full: i32,
    init_ms: i32,
    lead_ms: i32,
    primed: i32,
    pub summary: B,
}

impl Default for Nav {
    fn default() -> Self {
        let mut n = Nav {
            emit: false,
            active: 0,
            gen: 0,
            retired: B::new(),
            sender: B::new(),
            transport: B::new(),
            mode: 0,
            policy: 0,
            wake: 0,
            codec: 0,
            hz: 0,
            ch: 0,
            starts: 0,
            rebuf: 0,
            grace: 0,
            retry0: 0,
            retry1: 0,
            first: 0,
            min: 0,
            max: 0,
            worker: B::new(),
            native_rebuf: 0,
            part: 0,
            full: 0,
            init_ms: 0,
            lead_ms: -1,
            primed: 0,
            summary: B::new(),
        };
        n.reset();
        n.summary.clear();
        n
    }
}

/// `case "$v" in ''|*[!0-9]*|???????*) return 1`: 1..6자리 숫자.
fn six(v: &[u8]) -> bool {
    digits(v) && v.len() <= 6
}

impl Nav {
    fn reset(&mut self) {
        self.mode = -1;
        self.policy = -1;
        self.wake = -1;
        self.codec = -1;
        self.hz = -1;
        self.ch = -1;
        self.starts = 0;
        self.rebuf = 0;
        self.grace = -1;
        self.retry0 = 0;
        self.retry1 = 0;
        self.first = -1;
        self.min = -1;
        self.max = -1;
        self.worker.clear();
        self.native_rebuf = -1;
        self.part = -1;
        self.full = -1;
        self.init_ms = -1;
        self.lead_ms = -1;
        self.primed = 0;
        self.summary.clear();
    }

    fn value(&mut self) {
        let mut s = B::with_capacity(320);
        let fields: [(&[u8], i32); 19] = [
            (b"gen=", self.gen),
            (b" mode=", self.mode),
            (b" codec=", self.codec),
            (b" hz=", self.hz),
            (b" ch=", self.ch),
            (b" alt_starts=", self.starts),
            (b" alt_rebuf=", self.rebuf),
            (b" alt_grace=", self.grace),
            (b" alt_pcm_retry0=", self.retry0),
            (b" alt_pcm_retry1=", self.retry1),
            (b" alt_first_buf_min_ms=", self.min),
            (b" alt_first_buf_max_ms=", self.max),
            (b" native_rebuf=", self.native_rebuf),
            (b" policy=", self.policy),
            (b" wake=", self.wake),
            (b" part=", self.part),
            (b" full=", self.full),
            (b" init_ms=", self.init_ms),
            (b"", 0),
        ];
        for (k, v) in fields.iter().take(18) {
            s.extend_from_slice(k);
            put(&mut s, *v);
        }
        if self.lead_ms >= 0 {
            s.extend_from_slice(b" lead_ms=");
            put(&mut s,self.lead_ms);
            s.extend_from_slice(b" primed=");
            put(&mut s,self.primed);
        }
        self.summary = s;
    }

    fn end_matches(&self, sender: &[u8], body: &[u8]) -> bool {
        if self.sender.is_empty() {
            return true;
        }
        if before_last(sender, b"/") != before_last(&self.sender, b"/") {
            return false;
        }
        if sender == self.retired.as_slice() && sender != self.sender.as_slice() {
            return false;
        }
        if gm(body, b"*transportType([01])") {
            return after_last(body, b"transportType(") == self.transport.as_slice();
        }
        true
    }

    /// 기존 로거 `ll_nav_event`(TAG, MSG, STAMP, PID/TID). 성공 시 true.
    pub(crate) fn event(&mut self, tag: &[u8], msg: &[u8], stamp: &[u8], sender: &[u8]) -> bool {
        let body = trim_start(msg);
        self.emit = false;
        let j = cat(&[tag, b"/", body]);
        if gm(&j, b"CarPlayService/\\[ CarPlayService ] onSessionStarted() : transportType([01])") {
            self.retired.clear();
            if self.active == 1 {
                self.retired = self.sender.clone();
            }
            self.sender = sender.to_vec();
            self.transport = after_last(body, b"transportType(").to_vec();
            self.gen += 1;
            self.reset();
            self.active = 1;
        } else if sw(&j, b"CarPlayService/[ CarPlayService ] onSessionFinalized()") {
            if self.active != 1 || !self.end_matches(sender, body) {
                return false;
            }
            self.emit = true;
            self.active = 0;
            self.worker.clear();
            self.first = -1;
        } else {
            if self.active != 1 || before_last(sender, b"/") != before_last(&self.sender, b"/") {
                return false;
            }
            if sw(&j, b"CarPlayService/[ CarPlayService ] onAudioStreamStart() ") {
                let Some(t) = audio_callback_type(body) else { return false };
                if t == 101 {
                    self.worker = sender.to_vec();
                } else if self.worker == sender {
                    self.worker.clear();
                } else {
                    return false;
                }
            } else if sw(&j, b"CarPlayService/[ CarPlayService ] onAudioStreamStop() ") {
                if audio_callback_type(body) != Some(101) || self.worker.is_empty() {
                    return false;
                }
                self.worker.clear();
                self.first = -1;
                self.emit = true;
            } else if sw(&j, b"CarPlay_/") && ew(&j, b"[ DipoService ] --< StartAudio : NaviSound - DIPOALT") {
                self.first = millis(stamp);
                self.starts += 1;
            } else if sw(&j, b"TccCarPlay/[AirPlay] Alt audio setting up ") {
                let v = before(after(body, b"Alt audio setting up "), b" ");
                let c = before(v, b"/");
                let v = after(v, b"/");
                let rate = before(v, b"/");
                let ch = after(v, b"/");
                if !matches!(cat(&[rate, b"/", ch]).as_slice(), b"44100/1" | b"44100/2" | b"48000/1" | b"48000/2" | b"16000/1" | b"24000/1") {
                    return false;
                }
                self.codec = match c {
                    b"OPUS" | b"Opus" => 1,
                    b"PCM" | b"LPCM" => 2,
                    part if part == b"AAC-LC" => 3,
                    _ => -1,
                };
                self.hz = num(rate);
                self.ch = num(ch);
            } else if sw(&j, b"TccCarPlay/[AirPlay] Alt: Re-buffering:") {
                self.rebuf += 1;
            } else if sw(&j, b"TccCarPlay/[AirPlay] Alt: Buffering complete,") {
                if self.first < 0 {
                    return false;
                }
                let mut delta = millis(stamp) - self.first;
                self.first = -1;
                if delta < 0 {
                    delta += 86_400_000;
                }
                if delta > 120_000 {
                    return false;
                }
                if self.min < 0 || delta < self.min {
                    self.min = delta;
                }
                if delta > self.max {
                    self.max = delta;
                }
            } else if sw(&j, b"TccCarPlay/") && has(&j, b"ThreadPlayback() Start : Stream Type(101)") {
                self.worker = sender.to_vec();
            } else if sw(&j, b"TccCarPlay/") && has(&j, b"ThreadPlayback() Start : Stream Type(") {
                if self.worker != sender {
                    return false;
                }
                self.worker.clear();
            } else if sw(&j, b"TccCarPlay/") && gm(&j, b"TccCarPlay/*ThreadPlayback() : pcm_write failed retry([01])*") {
                if self.worker != sender {
                    return false;
                }
                if has(body, b"retry(0)") {
                    self.retry0 += 1;
                } else {
                    self.retry1 += 1;
                }
            } else if sw(&j, b"TccCarPlay/") && has(&j, b"ThreadPlayback() Stop : Stream Type(101)") {
                if self.worker != sender {
                    return false;
                }
                self.worker.clear();
                self.first = -1;
                self.emit = true;
            } else if sw(&j, b"TccCarPlay/")
                && (has(&j, b"danpung-nav-audio v=4 policy=") || has(&j, b"danpung-nav-audio v=3 policy=") || has(&j, b"danpung-nav-audio v=2 policy=") || has(&j, b"danpung-nav-audio v=1 mode="))
            {
                if !self.nav_audio(body) {
                    return false;
                }
            } else {
                return false;
            }
        }
        self.value();
        true
    }

    fn nav_audio(&mut self, body: &[u8]) -> bool {
        let v = trim_end(after(body, b"danpung-nav-audio "));
        let w = words(v);
        let (mut p, mut m, mut c, mut wk, mut pt, mut fl, mut im) = (
            &b"-1"[..],
            &b"-1"[..],
            &b"-1"[..],
            &b"-1"[..],
            &b"-1"[..],
            &b"-1"[..],
            &b"-1"[..],
        );
        let (rate, ch, r, g);
        let f = |i: usize, k: &[u8]| -> &[u8] { chop(w.get(i).copied().unwrap_or_default(), k) };
        match (w.first().copied().unwrap_or_default(), w.len()) {
            (b"v=4", 13) | (b"v=3", 11) => {
                p = f(1, b"policy=");
                c = f(2, b"codec=");
                rate = f(3, b"hz=");
                ch = f(4, b"ch=");
                r = f(5, b"rebuf=");
                g = f(6, b"grace=");
                wk = f(7, b"wake=");
                pt = f(8, b"part=");
                fl = f(9, b"full=");
                im = f(10, b"init_ms=");
                let mut want = cat(&[
                    if w.len()==13 { b"v=4 policy=" } else { b"v=3 policy=" }, p, b" codec=", c, b" hz=", rate, b" ch=", ch, b" rebuf=", r, b" grace=", g, b" wake=", wk, b" part=", pt,
                    b" full=", fl, b" init_ms=", im,
                ]);
                if w.len()==13 {
                    let (ms,n)=(f(11,b"lead_ms="),f(12,b"primed="));
                    // Read both archived trial reports and current v4 rows.
                    // These are historical wire values, not playback controls.
                    if !matches!(ms, b"0" | b"40" | b"60" | b"80" | b"100" | b"120") || !six(n) {
                        return false;
                    }
                    want.extend_from_slice(&cat(&[b" lead_ms=", ms, b" primed=", n]));
                }
                if v != want.as_slice() || !six(wk) || !six(pt) || !six(fl) || !six(im) || num(im) > 120_000 {
                    return false;
                }
                if !pcr(p, c, rate, ch) {
                    return false;
                }
            }
            (b"v=2", 8) => {
                p = f(1, b"policy=");
                c = f(2, b"codec=");
                rate = f(3, b"hz=");
                ch = f(4, b"ch=");
                r = f(5, b"rebuf=");
                g = f(6, b"grace=");
                wk = f(7, b"wake=");
                let want = cat(&[b"v=2 policy=", p, b" codec=", c, b" hz=", rate, b" ch=", ch, b" rebuf=", r, b" grace=", g, b" wake=", wk]);
                if v != want.as_slice() || !six(wk) || !pcr(p, c, rate, ch) {
                    return false;
                }
            }
            (b"v=1", 6) => {
                m = f(1, b"mode=");
                rate = f(2, b"hz=");
                ch = f(3, b"ch=");
                r = f(4, b"rebuf=");
                g = f(5, b"grace=");
                let want = cat(&[b"v=1 mode=", m, b" hz=", rate, b" ch=", ch, b" rebuf=", r, b" grace=", g]);
                if v != want.as_slice() || !matches!(m, [b'0'..=b'2']) {
                    return false;
                }
            }
            _ => return false,
        }
        if !matches!(cat(&[rate, b"/", ch]).as_slice(), b"48000/1" | b"48000/2" | b"44100/1" | b"44100/2" | b"16000/1" | b"24000/1") {
            return false;
        }
        if !six(r) || !six(g) {
            return false;
        }
        if w.len()==13 {
            self.lead_ms = num(f(11,b"lead_ms="));
            self.primed = self.primed.saturating_add(num(f(12,b"primed=")));
        }
        self.mode = num(m);
        self.policy = num(p);
        self.hz = num(rate);
        self.ch = num(ch);
        self.emit = true;
        if num(p) >= 0 {
            self.codec = if matches!(c, b"1" | b"2") { num(c) } else { -1 };
            if self.wake < 0 {
                self.wake = 0;
            }
            self.wake += num(wk);
        }
        if self.grace < 0 {
            self.grace = 0;
        }
        if self.native_rebuf < 0 {
            self.native_rebuf = 0;
        }
        self.grace += num(g);
        self.native_rebuf += num(r);
        if num(im) >= 0 {
            if self.part < 0 {
                self.part = 0;
            }
            if self.full < 0 {
                self.full = 0;
            }
            self.part += num(pt);
            self.full += num(fl);
            self.init_ms = num(im);
        }
        true
    }
}

/// `case "$_p/$_c/$_rate/$_ch" in [01]/[012]/*|2/1/48000/1)`.
fn pcr(p: &[u8], c: &[u8], rate: &[u8], ch: &[u8]) -> bool {
    let j = cat(&[p, b"/", c, b"/", rate, b"/", ch]);
    gm(&j, b"[01]/[012]/*") || j == b"2/1/48000/1"
}

// ---------------------------------------------------------------- 상세 기록 개인정보

/// 기존 로거 `ll_private_detail_field`(소문자 입력).
pub(crate) fn private_detail_field(l: &[u8]) -> bool {
    has2(l, b"destination", b"name")
        || gm(l, b"*cross*road*name*")
        || gm(l, b"*after*maneuver*road*name*")
        || has2(l, b"maneuver", b"description")
        || has(l, b"showdevicechangebroadcast")
        || has2(l, b"connection", b"name")
        || has2(l, b"connecteddevice", b"name")
}

/// 기존 로거 `ll_private_detail_numbers`: `LL_DETAIL_NUMBERS`.
pub(crate) fn private_detail_numbers(line: &[u8]) -> B {
    let text: B = after(line, b": ")
        .iter()
        .map(|&c| if matches!(c, b',' | b';' | b'|' | b'=' | b':' | b'{' | b'}' | b'[' | b']') { b' ' } else { c })
        .collect();
    let w = words(&text);
    let mut out = B::new();
    let mut count = 0;
    let mut i = 0usize;
    while w.len().saturating_sub(i) > 1 && count < 16 {
        let key = w[i];
        i += 1;
        let label: &[u8] = match key {
            part if part == b"distance"
                || part == b"mdistanceremaing"
                || part == b"mdistanceremaining"
                || part == b"mdistancetonextmaneuver" => b"distance",
            part if crate::is_one_of(part, &[
                b"direction", b"mdirection", b"turn", b"turncode",
                b"mturncode", b"mmaneuvertype", b"pptype", b"transfertype",
                b"status", b"mrouteguidancestate",
            ]) => key,
            _ => continue,
        };
        let v = w[i];
        if !digits(v) || v.len() >= 8 {
            continue;
        }
        out.push(b' ');
        out.extend_from_slice(label);
        out.push(b'=');
        out.extend_from_slice(v);
        count += 1;
        i += 1;
    }
    out
}

fn run_digits(s: &[u8], start: usize) -> usize {
    s.get(start..)
        .unwrap_or_default()
        .iter()
        .take_while(|c| c.is_ascii_digit())
        .count()
}

fn phone_right_ok(s: &[u8], end: usize) -> bool {
    let Some(&c) = s.get(end) else {
        return true;
    };
    if c.is_ascii_alphanumeric() || c == b'_' {
        return false;
    }
    if matches!(c, b'.' | b':' | b'-') && s.get(end + 1).is_some_and(u8::is_ascii_digit) {
        return false;
    }
    true
}

fn phone_inner_len(s: &[u8], i: usize) -> usize {
    let Some(&first) = s.get(i) else {
        return 0;
    };
    if first == b'+' {
        if !matches!(s.get(i + 1), Some(b'1'..=b'9'))
            || (i > 0 && s[i - 1].is_ascii_digit())
        {
            return 0;
        }
        let rest = &s[i + 1..];
        let end = rest
            .iter()
            .position(|c| !c.is_ascii_digit() && *c != b'-')
            .unwrap_or(rest.len());
        let mut n = &rest[..end];
        if rest
            .get(end)
            .is_some_and(|c| c.is_ascii_alphanumeric() || *c == b'_')
            && !n.ends_with(b"-")
        {
            return 0;
        }
        while let Some(prefix) = n.strip_suffix(b"-") {
            n = prefix;
        }
        if !has(n, b"--") && (7..=15).contains(&n.iter().filter(|c| c.is_ascii_digit()).count()) {
            return 1 + n.len();
        }
        return 0;
    }
    if !first.is_ascii_digit() || (i > 0 && s[i - 1].is_ascii_digit()) {
        return 0;
    }
    // Dash-separated phone: [1-]DD[D]-DDD[D]-DDDD (including letter-prefixed tags like Call010-8877-6655).
    {
        let mut p = i;
        let mut g1 = run_digits(s, p);
        let mut has_us_one = false;
        if g1 == 1
            && s[p] == b'1'
            && s.get(p + 1) == Some(&b'-')
            && (i == 0 || !s[i - 1].is_ascii_alphanumeric())
        {
            p += 2;
            g1 = run_digits(s, p);
            has_us_one = true;
        }
        let area_ok = if has_us_one {
            g1 == 3
        } else if i > 0 && s[i - 1].is_ascii_alphabetic() {
            (g1 == 2 && s[p] == b'0') || g1 == 3
        } else {
            matches!(g1, 2 | 3)
        };
        if area_ok && s.get(p + g1) == Some(&b'-') {
            let p2 = p + g1 + 1;
            let g2 = run_digits(s, p2);
            if matches!(g2, 3 | 4) && s.get(p2 + g2) == Some(&b'-') {
                let p3 = p2 + g2 + 1;
                let g3 = run_digits(s, p3);
                let end = p3 + 4;
                let uuid_tail = i > 0
                    && s[i - 1].is_ascii_hexdigit()
                    && s.get(end) == Some(&b'-')
                    && s.get(end + 1).is_some_and(u8::is_ascii_hexdigit);
                if g3 == 4 && !uuid_tail && phone_right_ok(s, end) {
                    return end - i;
                }
            }
        }
    }
    // Dot or single-space separated domestic/NANP phone: 010.1234.5678, 010 1234 5678, 202.555.0100.
    if i == 0 || s[i - 1] != b'.' {
        let g1 = run_digits(s, i);
        let sep = s.get(i + g1).copied();
        let area_ok = match sep {
            Some(b'.') => {
                (first == b'0' && matches!(g1, 2 | 3))
                    || (g1 == 3 && (i == 0 || !s[i - 1].is_ascii_alphanumeric()))
            }
            Some(b' ') => first == b'0' && matches!(g1, 2 | 3),
            _ => false,
        };
        if area_ok {
            let p2 = i + g1 + 1;
            let g2 = run_digits(s, p2);
            if matches!(g2, 3 | 4) && s.get(p2 + g2).copied() == sep {
                let p3 = p2 + g2 + 1;
                let g3 = run_digits(s, p3);
                let end = p3 + 4;
                if g3 == 4 && phone_right_ok(s, end) {
                    return end - i;
                }
            }
        }
    }
    0
}

/// Returns the byte length of a phone number starting at `s[i]` (0 if none), including
/// parenthesized area/country code formats: `(202) 555-0100`, `(010) 1234-5678`,
/// `(+82) 10-1234-5678`, `(02) 123-4567`, as well as `(010-5555-0101)` and plain phone formats.
pub(crate) fn phone_match_len(s: &[u8], i: usize) -> usize {
    if s.get(i) == Some(&b'(') {
        if s.get(i + 1) == Some(&b'+') {
            let cc_start = i + 2;
            let cc_len = run_digits(s, cc_start);
            if (1..=3).contains(&cc_len)
                && s.get(cc_start).is_some_and(|&c| c != b'0')
                && s.get(cc_start + cc_len) == Some(&b')')
            {
                let mut p = cc_start + cc_len + 1;
                if s.get(p).is_some_and(|c| matches!(c, b' ' | b'-' | b'.')) {
                    p += 1;
                }
                let g1 = run_digits(s, p);
                if (2..=3).contains(&g1)
                    && s.get(p + g1).is_some_and(|c| matches!(c, b'-' | b'.' | b' '))
                {
                    let p2 = p + g1 + 1;
                    let g2 = run_digits(s, p2);
                    if (3..=4).contains(&g2)
                        && s.get(p2 + g2)
                            .is_some_and(|c| matches!(c, b'-' | b'.' | b' '))
                    {
                        let p3 = p2 + g2 + 1;
                        let g3 = run_digits(s, p3);
                        let end = p3 + 4;
                        if g3 == 4 && phone_right_ok(s, end) {
                            return end - i;
                        }
                    }
                }
                if (3..=4).contains(&g1)
                    && s.get(p + g1).is_some_and(|c| matches!(c, b'-' | b'.' | b' '))
                {
                    let p2 = p + g1 + 1;
                    let g2 = run_digits(s, p2);
                    let end = p2 + 4;
                    if g2 == 4 && phone_right_ok(s, end) {
                        return end - i;
                    }
                }
            }
        } else {
            let area_start = i + 1;
            let area_len = run_digits(s, area_start);
            let valid_area = (area_len == 2 && s.get(area_start) == Some(&b'0'))
                || (3..=4).contains(&area_len);
            if valid_area && s.get(area_start + area_len) == Some(&b')') {
                let mut p = area_start + area_len + 1;
                if s.get(p).is_some_and(|c| matches!(c, b' ' | b'-' | b'.')) {
                    p += 1;
                }
                let exch = run_digits(s, p);
                if (3..=4).contains(&exch)
                    && s.get(p + exch)
                        .is_some_and(|c| matches!(c, b'-' | b'.' | b' '))
                {
                    let p2 = p + exch + 1;
                    let sub = run_digits(s, p2);
                    let end = p2 + 4;
                    if sub == 4 && phone_right_ok(s, end) {
                        return end - i;
                    }
                }
            }
        }
        let inner = phone_inner_len(s, i + 1);
        if inner > 0 && s.get(i + 1 + inner) == Some(&b')') && phone_right_ok(s, i + 2 + inner) {
            return inner + 2;
        }
        return 0;
    }
    phone_inner_len(s, i)
}

/// A phone match can start only at a digit, an opening parenthesis or a
/// plus sign. The full validator still sees both neighbouring bytes.
fn phone_starts(s: &[u8]) -> impl Iterator<Item = usize> + '_ {
    s.iter().enumerate().filter_map(|(i, &b)| matches!(b, b'0'..=b'9' | b'(' | b'+').then_some(i))
}

pub(crate) fn has_phone(s: &[u8]) -> bool {
    phone_starts(s).any(|i| phone_match_len(s, i) > 0)
}

pub(crate) fn mask_phones(s: &[u8]) -> (B, bool) {
    let masked = mask_phone_spans(s);
    let changed = matches!(masked, std::borrow::Cow::Owned(_));
    (masked.into_owned(), changed)
}

/// Skip already masked ranges, and do not allocate for ordinary log lines.
pub(super) fn mask_phone_spans(s: &[u8]) -> std::borrow::Cow<'_, [u8]> {
    let mut out = B::new();
    let mut start = 0;
    for i in phone_starts(s) {
        if i < start { continue; }
        let len = phone_match_len(s, i);
        if len != 0 {
            if start == 0 { out.reserve(s.len()); }
            out.extend_from_slice(&s[start..i]);
            out.extend_from_slice(b"<PHONE>");
            start = i.saturating_add(len).min(s.len());
        }
    }
    if start == 0 {
        return std::borrow::Cow::Borrowed(s);
    }
    out.extend_from_slice(&s[start..]);
    std::borrow::Cow::Owned(out)
}

/// 기존 로거 `ll_private_detail_identity`. 도중에 자르지 않은 원래 대소문자의 식별자를 검사한다.
pub(crate) fn private_detail_identity(line: &[u8]) -> bool {
    let word = |c: &u8| c.is_ascii_alphanumeric() || *c == b'_';
    if line.split(|c| !word(c)).any(|w| {
        if w.len() == 17 && w.iter().any(u8::is_ascii_digit) {
            let upper_vin = w
                .iter()
                .all(|c| matches!(c, b'A'..=b'H' | b'J'..=b'N' | b'P' | b'R'..=b'Z' | b'0'..=b'9'))
                && w.iter().any(u8::is_ascii_uppercase);
            let lower_vin = w
                .iter()
                .all(|c| matches!(c, b'a'..=b'h' | b'j'..=b'n' | b'p' | b'r'..=b'z' | b'0'..=b'9'))
                && w.iter().any(u8::is_ascii_lowercase);
            if upper_vin || lower_vin {
                return true;
            }
        }
        // 무구분자 12자리 MAC(`mac_compact12`): 16진수 12자 + 영문 hex 최소 1자(순수 12자리 숫자는 d9_at가 <NUM>으로 가린다).
        w.len() == 12
            && w.iter().all(u8::is_ascii_hexdigit)
            && w.iter().any(|c| matches!(c, b'a'..=b'f' | b'A'..=b'F'))
    }) {
        return true;
    }
    // 36자 표준 UUID(8-4-4-4-12 hex).
    if line.contains(&b'-')
        && line.split(|c| !word(c) && *c != b'-').any(|w| {
            w.len() == 36
                && w.iter().enumerate().all(|(idx, c)| {
                    if matches!(idx, 8 | 13 | 18 | 23) { *c == b'-' } else { c.is_ascii_hexdigit() }
                })
        })
    {
        return true;
    }
    if has_phone(line) {
        return true;
    }
    if line.contains(&b'-') && line.split(|c| !word(c) && *c != b'-').any(|w| {
        let (mut area, mut exchange) = (false, false);
        for group in w.split(|&c| c == b'-') {
            let n = if digits(group) { group.len() } else { 0 };
            if exchange && n == 4 {
                return true;
            }
            exchange = area && matches!(n, 3 | 4);
            area = matches!(n, 2 | 3);
        }
        false
    }) {
        return true;
    }
    // 점(.) 또는 단일 공백 구분 국내 전화번호(예: 010.1234.5678, 010 1234 5678).
    for sep in *b". " {
        if line.contains(&sep) {
            let mut groups = line.split(|&c| c == sep);
            let (Some(mut first), Some(mut mid)) = (groups.next(), groups.next()) else { continue; };
            for last in groups {
                let first_tail = first
                    .rsplit(|c: &u8| !word(c))
                    .next()
                    .unwrap_or_default();
                let last_head = last
                    .split(|c: &u8| !word(c))
                    .next()
                    .unwrap_or_default();
                if first_tail.first() == Some(&b'0')
                    && matches!(first_tail.len(), 2 | 3)
                    && digits(first_tail)
                    && matches!(mid.len(), 3 | 4)
                    && digits(mid)
                    && last_head.len() == 4
                    && digits(last_head)
                {
                    return true;
                }
                first = mid;
                mid = last;
            }
        }
    }
    line.split(|&c| c == b'+').skip(1).any(|rest| {
        if !matches!(rest.first(), Some(b'1'..=b'9')) {
            return false;
        }
        let end = rest.iter().position(|c| !c.is_ascii_digit() && *c != b'-').unwrap_or(rest.len());
        let mut n = &rest[..end];
        if rest.get(end).is_some_and(word) && !n.ends_with(b"-") {
            return false;
        }
        while let Some(prefix) = n.strip_suffix(b"-") {
            n = prefix;
        }
        !has(n, b"--") && (7..=15).contains(&n.iter().filter(|c| c.is_ascii_digit()).count())
    })
}

/// 기존 로거 `ll_private_network_text`(소문자 입력).
pub(crate) fn private_network_text(s: &[u8]) -> bool {
    const KEYS: [&[u8]; 10] = [
        b"ssid", b"psk", b"passphrase", b"password", b"passwd", b"presharedkey", b"pre_shared_key", b"pre-shared", b"wep_key", b"sae_",
    ];
    static NETWORK: super::literals::Literals = super::literals::Literals::new(&KEYS);
    if NETWORK.occurs_in(s) || has(s, b"wlx") && gm(s, b"*wlx[0-9a-f][0-9a-f]*") {
        return true;
    }
    if s.iter().filter(|&&c| c == b'.').nth(2).is_some() && gm(s, b"*+([0-9]).+([0-9]).+([0-9]).+([0-9])*") {
        return true;
    }
    if !s.contains(&b':') {
        return false;
    }
    if has(s, b"::") {
        let sp = cat(&[b" ", s, b" "]);
        if gm(&sp, b"*[!a-z0-9_:]*([0-9a-f:])::*([0-9a-f:])[!a-z0-9_:]*")
            || gm(&sp, b"*:+([0-9a-f])*([0-9a-f:])::*([0-9a-f:])[!a-z0-9_:]*")
            || gm(&sp, b"*:::+([0-9a-f:])[!a-z0-9_:]*")
        {
            return true;
        }
    }
    s.iter().filter(|&&c| c == b':').nth(6).is_some()
        && gm(s, b"*+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f]):+([0-9a-f])*")
}

// Producers use the diagnostic name either as logcat tag or as the first
// message word, optionally after the timestamped src=aa/cp envelope.
const DIAGNOSTIC_NAMES: &[&[u8]] = &[
    b"danpung-cpc-admit",
    b"climprobe",
    b"aadisp",
    b"aavcfg",
    b"aatouch",
    b"aacompact",
    b"aasnap",
    b"ccbind",
    b"cpdisp",
    b"stockrestore",
];

pub(crate) fn mirrored_diagnostic(body: &[u8]) -> bool {
    let name = before(body, b" ");
    DIAGNOSTIC_NAMES.contains(&name)
        || (super::records::lossless_probe_version(name).is_some()
            && !(name == b"cpuisync" && body.starts_with(b"cpuisync v=1 ")))
}

fn has_long_digit_run(s: &[u8]) -> bool {
    let mut run = 0usize;
    for &b in s {
        if b.is_ascii_digit() {
            run += 1;
            if run >= 7 {
                return true;
            }
        } else {
            run = 0;
        }
    }
    false
}

pub(crate) fn is_safe_diagnostic_tag(tag: &[u8]) -> bool {
    !tag.is_empty()
        && tag.len() <= 64
        && tag.iter().all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-' | b'.'))
        && !has_long_digit_run(tag)
        // Basic preserves the original tag. Refuse any identifier the
        // detail and USB filters would have to replace in that same tag.
        && !super::detail::has_identifier(tag)
        && !private_detail_identity(tag)
        && !private_network_text(&folded(tag))
}

fn checked_diagnostic<'a>(tag: &'a [u8], body: &'a [u8]) -> Option<(&'a [u8], &'a [u8])> {
    // Most rows do not carry an envelope. Validate identity only for
    // recognized records, before constructing any presentation bytes.
    if tag.is_empty() || tag.len() > 64 {
        return None;
    }
    let row = diagnostic_parts(tag, body)?;
    is_safe_diagnostic_tag(tag).then_some(row)
}

pub(super) fn has_numeric_diagnostic(tag: &[u8], body: &[u8]) -> bool {
    checked_diagnostic(tag, body).is_some()
}

pub(crate) fn numeric_diagnostic(tag: &[u8], body: &[u8]) -> Option<Vec<u8>> {
    let (name, fields) = checked_diagnostic(tag, body)?;
    Some(cat(&[name, b" ", fields]))
}

pub(super) fn diagnostic_parts<'a>(tag: &'a [u8], body: &'a [u8]) -> Option<(&'a [u8], &'a [u8])> {
    let (name, fields) = super::records::strip_diagnostic_envelope(tag, body)?;
    // The original compact layout has a stricter v1 contract for geometry.
    if name == b"aacompact" && tag == b"DanpungLane" && fields.starts_with(b"v=1 ") {
        return None;
    }
    if !mirrored_diagnostic(name) || fields.len() > 480 || !fields.starts_with(b"v=") || !canon(fields) {
        return None;
    }
    if let Some(valid) = super::records::producer(name, fields) {
        return valid.then_some((name, fields));
    }
    // Schema keys are short labels. Never allow arbitrary text, identifiers
    // or long digit strings to pass as a numeric measurement.
    let private = folded(fields);
    if private_network_text(&private)
        || private_detail_identity(fields)
        || [
            b"pair".as_slice(),
            b"serial",
            b"phone",
            b"vin=",
            b"address",
            b"mac=",
            b"name=",
            b"token",
            b"secret",
        ]
        .iter()
        .any(|s| has(&private, s))
    {
        return None;
    }
    for word in fields.split(|&b| b == b' ') {
        let sep = word.iter().position(|&b| b == b'=')?;
        let (key, value) = (&word[..sep], &word[sep + 1..]);
        if key.is_empty()
            || key.len() > 24
            || !key[0].is_ascii_alphabetic()
            || !key.iter().all(|b| b.is_ascii_alphanumeric() || *b == b'_')
        {
            return None;
        }
        for n in value.split(|&b| matches!(b, b'x' | b',' | b'/')) {
            let unsigned = n.strip_prefix(b"-").unwrap_or(n);
            if unsigned.is_empty()
                || unsigned.len() > 8
                || !digits(unsigned)
                || unsigned.len() > 1 && unsigned[0] == b'0'
            {
                return None;
            }
        }
    }
    Some((name, fields))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn literal_search_matches_naive_oracle_in_both_directions() {
        for hay in [b"".as_slice(), b"ababaccbacab", b"aaaaaaaaaa", b"\0\xff\xaa\x89\xff\xaa",
                    b"12-18 19:00:00.120 I Test: aa.aacompact v=2"] {
            for first in 0..=hay.len() {
                for end in first..=hay.len() {
                    let needle = &hay[first..end];
                    for n in 0..=hay.len() {
                        let text = &hay[..n];
                        let matches = |i:&usize| text[*i..].starts_with(needle);
                        assert_eq!(find(text, needle), (0..=n).find(matches));
                        assert_eq!(rfind(text, needle), (0..=n).rev().find(matches));
                    }
                }
            }
        }
    }

    #[test]
    fn numbers() {
        assert!(diag_int(b"-1", -1, 3));
        assert!(!diag_int(b"-1", 0, 3));
        assert!(!diag_int(b"-2", -5, 3));
        assert!(!diag_int(b"01", 0, 3));
        assert!(diag_int(b"0", 0, 3));
        assert!(!diag_int(b"123456789", 0, 999999999));
        assert!(ranged(b"-32768", -32768, 32767));
        assert!(!ranged(b"-0", -1, 1));
        assert!(ranged(b"2147483647", 0, 2147483647));
        assert!(!ranged(b"2147483648", 0, 2147483647));
        assert!(cp_link_int_ok(b"-2147483648", true));
        assert!(!cp_link_int_ok(b"-2147483649", true));
        assert!(!cp_link_int_ok(b"-0", true));
        assert!(!cp_link_int_ok(b"-1", false));
        assert_eq!(num(b"4294967297"), 1);
        assert_eq!(nb(-42), b"-42");
    }

    #[test]
    fn fixed() {
        let spec = b"v:1:1 seq:1:99999999 ch:0:99 mode:0:9 frames:1:99 aac:0:1 buf:0:1";
        assert!(fixed_fields(spec, b"v=1 seq=5 ch=3 mode=1 frames=2 aac=0 buf=1"));
        assert!(!fixed_fields(spec, b"v=1 seq=5 ch=3 mode=1 frames=2 aac=0 buf=1 x=1"));
        assert!(!fixed_fields(spec, b"v=1  seq=5 ch=3 mode=1 frames=2 aac=0 buf=1"));
        assert!(!fixed_fields(spec, b"v=1 seq=05 ch=3 mode=1 frames=2 aac=0 buf=1"));
        assert!(fixed_fields(b"a:-99999999:99999999", b"a=-5"));
    }

    #[test]
    fn canonical_spacing_matches_explicit_ifs_join() {
        let alphabet = b"a 9\t\n\r\0\x80";
        for length in 0..=5 {
            for mut seed in 0..alphabet.len().pow(length) {
                let mut data = [0; 5];
                for byte in data.iter_mut().take(length as usize) {
                    *byte = alphabet[seed % alphabet.len()];
                    seed /= alphabet.len();
                }
                let line = &data[..length as usize];
                let fields: Vec<_> = line.split(|&b| b == b' ' || b == b'\t' || b == b'\n')
                    .filter(|s| !s.is_empty()).collect();
                assert_eq!(canon(line), fields.join(&b' ') == line, "{line:?}");
            }
        }
    }

    #[test]
    fn link_record_requires_the_complete_versioned_key_sequence() {
        let v2 = "v=2 gen=1 ka_prof=0 ka_err=-5 lp_neg=1 first_end=0 end_err=0 scr_phase=2 scr_exp=1 scr_got=1 scr_err=0 grace_try=0 grace_ok=0 grace_fail=0 grace_cancel=0 dt_scr_end_ms=-1 dt_rtsp_ms=10 dt_aud_ms=0 dt_scr_ms=3 real_end=1 real_end_err=-1 bg_td_cnt=0 last_scr_phase=2 last_scr_exp=0 last_scr_got=0 last_scr_err=0 dt_http_ms=10 dt_ka3_ms=-1";
        assert!(cp_link_fields_ok(v2.as_bytes()));
        for bad in [
            v2.replace("v=2", "v=1"),
            v2.replace(" gen=", "  gen="),
            v2.replace(" gen=", "\tgen="),
            v2.replace("ka_prof=", "ka_prof"),
            v2.replace("last_scr_exp=0 last_scr_got=0", "last_scr_got=0 last_scr_exp=0"),
            v2.replace(" dt_ka3_ms=-1", ""),
            v2.replace("ka_err=-5", "ka_err=-2147483649"),
            format!("{v2} extra=3"),
            format!("{v2} "),
        ] {
            assert!(!cp_link_fields_ok(bad.as_bytes()), "{bad}");
        }
    }

    #[test]
    fn split() {
        assert_eq!(words(b" a\tb  c "), vec![&b"a"[..], b"b", b"c"]);
        assert!(canon(b"a b c"));
        assert!(!canon(b"a  b"));
        assert!(!canon(b" a"));
        assert!(!canon(b"a\tb"));
        assert!(canon(b""));
    }

    #[test]
    fn privacy() {
        assert!(private_network_text(b"ip 192.168.0.1 x"));
        assert!(private_network_text(b"addr fe80::1 x"));
        assert!(!private_network_text(b"std::string"));
        assert!(private_network_text(b"ssid=foo"));
        assert_eq!(private_detail_numbers(b"x: distance=12, turn:3 status 9"), b" distance=12 turn=3 status=9");
    }

    #[test]
    fn exact_word_count_uses_shell_whitespace() {
        for s in [b"".as_slice(), b"  \n\t  a\t \nb \tc  ", b"x y", b"x y z a b c d"] {
            assert_eq!(exact_words::<3>(s), words(s).try_into().ok());
        }
    }

    #[test]
    fn candidate_positions_preserve_phone_redaction() {
        for prefix in 0u8..=255 {
            for sample in [b"(202) 555-0100".as_slice(), b"+1-202-555-0110", b"2 10-00", b"010-0000-0000", b"123.45.67.89"] {
                let s = cat(&[&[prefix], sample, b" / ", sample, &[prefix]]);
                let mut expected = Vec::new();
                let mut at = 0;
                while at < s.len() {
                    let count = phone_match_len(&s, at);
                    if count > 0 {
                        expected.extend_from_slice(b"<PHONE>");
                        at += count;
                    } else {
                        expected.push(s[at]);
                        at += 1;
                    }
                }
                let hit = expected != s;
                assert_eq!(has_phone(&s), hit);
                assert_eq!(mask_phones(&s), (expected, hit));
            }
        }
    }

    #[test]
    fn parenthesized_and_attached_phone_numbers_mask_without_false_positives() {
        for (input, expected) in [
            ("call (202) 555-0100 now", "call <PHONE> now"),
            ("dial (010) 1234-5678 ok", "dial <PHONE> ok"),
            ("intl (+82) 10-1234-5678 end", "intl <PHONE> end"),
            ("seoul (02) 123-4567 office", "seoul <PHONE> office"),
            ("Call010-8877-6655: climprobe", "Call<PHONE>: climprobe"),
            ("Tag(202) 555-0144: climprobe", "Tag<PHONE>: climprobe"),
            ("010-7391-8462 / 010.7391.8462 / 010 7391 8462", "<PHONE> / <PHONE> / <PHONE>"),
            ("enclosed (010-5555-0101) end", "enclosed <PHONE> end"),
        ] {
            assert!(private_detail_identity(input.as_bytes()), "{input}");
            let (masked, changed) = mask_phones(input.as_bytes());
            assert!(changed, "{input}");
            assert_eq!(String::from_utf8(masked).unwrap(), expected, "{input}");
        }

        for safe in [
            "1920x720@160 sv=1280x720@0,0",
            "12-10 09:00:00.100 410 422 I DanpungClimate",
            "2026-12-10 08:35:06.123 t=1700000000",
            "foo(123) streamType(101) retry(0)",
            "tuple (0, 1) and (-9, -9, -9, -9)",
            "1 2 1920 720 290 109 108 2 60 6",
            "file_bytes=120 340 5600 0 0 0 0 0",
            "(12) 345-6789",
            "(202) 555-0100.99",
        ] {
            assert!(!has_phone(safe.as_bytes()), "{safe}");
            let (masked, changed) = mask_phones(safe.as_bytes());
            assert!(!changed, "{safe}");
            assert_eq!(masked, safe.as_bytes(), "{safe}");
        }
        assert!(numeric_diagnostic(b"OEMRenderer", b"aadisp v=1 seq=3").is_some());
        assert!(numeric_diagnostic(b"Call010-8877-6655", b"aadisp v=1 seq=3").is_none());
        assert!(numeric_diagnostic(b"Tag(202) 555-0144", b"aadisp v=1 seq=3").is_none());
        assert!(numeric_diagnostic(b"Tag01073918462", b"aadisp v=1 seq=3").is_none());
    }

    #[test]
    fn numeric_body_does_not_authorize_an_identifier_in_the_source_tag() {
        let row = b"aadisp v=1 seq=3";
        for unsafe_tag in [
            b"AA-1b-2C-30-ef-9a".as_slice(),
            b"AA_1b_2C_30_ef_9a",
            b"Unit.0xABCDEFAAbbCC",
            b"Unit.0123aBcDeF987654",
            b"Serial_DEMO",
            b"AFECEDEBAFFECAFE",
        ] {
            assert!(numeric_diagnostic(unsafe_tag, row).is_none());
        }
        for tag in [b"DanpungLane".as_slice(), b"DanpungCpLanes", b"DanpungExistingAp", b"OEM.Render_01"] {
            assert!(numeric_diagnostic(tag, row).is_some());
        }
    }

    #[test]
    fn cplink() {
        let v1 = b"v=1 gen=1 ka_prof=0 ka_err=-5 lp_neg=1 first_end=0 end_err=0 scr_phase=2 scr_exp=1 scr_got=1 scr_err=0 grace_try=0 grace_ok=0 grace_fail=0 grace_cancel=0 dt_scr_end_ms=-1 dt_rtsp_ms=10 dt_aud_ms=0 dt_scr_ms=3";
        let msg = cat(&[b"  [AirPlay] danpung-cp-link ", v1, b" \t"]);
        assert_eq!(cp_link_message(&msg).as_deref(), Some(&v1[..]));
        assert_eq!(cp_link_event(b"TccCarPlay", b"AirPlay session ended: x Reason=-6"), Some((20, -6)));
        assert_eq!(cp_link_event(b"TccCarPlay", b"Keep-Alive x Timed Out"), Some((9, 0)));
        assert_eq!(cp_link_event(b"hostapd", b"wlan0: AP-STA-CONNECTED aa"), Some((14, 0)));
    }
}

#[cfg(test)]
mod voice_tests {
    use super::Nav;
    #[test]
    fn navigation_lead_log_counts_actual_starts_and_rejects_malformed_values() {
        let mut n = Nav::default();
        let old="danpung-nav-audio v=3 policy=2 codec=1 hz=48000 ch=1 rebuf=2 grace=1 wake=1 part=2 full=0 init_ms=180";
        assert!(n.nav_audio(old.as_bytes()));
        n.value();
        assert!(!n.summary.windows(8).any(|v| v == b"lead_ms="));
        let prefix = old.replace("v=3", "v=4");
        for tail in [
            "",
            " lead_ms=0100 primed=1",
            " lead_ms=121 primed=1",
            " lead_ms=60 primed=1000000",
            " lead_ms=40 primed=2 extra",
        ] {
            assert!(!n.nav_audio(format!("{prefix}{tail}").as_bytes()));
        }
        for (ms, end) in [(40, 2), (80, 4), (0, 6), (60, 8), (120, 10), (100, 12)] {
            assert!(n.nav_audio(format!("{prefix} lead_ms={ms} primed=2").as_bytes()));
            n.value();
            assert!(n
                .summary
                .ends_with(format!("lead_ms={ms} primed={end}").as_bytes()));
        }
    }
}
