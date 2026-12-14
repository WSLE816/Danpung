// SPDX-License-Identifier: GPL-3.0-or-later
//! 한 세션의 워커가 소유하는 비식별 연결 기록. 시간은 사건 발생 때의 단조 시계(ms)를 쓴다.

#[cfg(any(target_os = "android", test))]
pub(crate) mod history;

pub const FIELD_COUNT: usize = 28;
pub const FIELD_NAMES: [&str; FIELD_COUNT] = [
    "v",
    "gen",
    "ka_prof",
    "ka_err",
    "lp_neg",
    "first_end",
    "end_err",
    "scr_phase",
    "scr_exp",
    "scr_got",
    "scr_err",
    "grace_try",
    "grace_ok",
    "grace_fail",
    "grace_cancel",
    "dt_scr_end_ms",
    "dt_rtsp_ms",
    "dt_aud_ms",
    "dt_scr_ms",
    "real_end",
    "real_end_err",
    "bg_td_cnt",
    "last_scr_phase",
    "last_scr_exp",
    "last_scr_got",
    "last_scr_err",
    "dt_http_ms",
    "dt_ka3_ms",
];

#[derive(Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum EndCause {
    Disconnect = 1,
    SessionDied = 2,
    WholeTeardown = 3,
    StreamTeardown = 4,
}

#[derive(Clone, Copy, Eq, PartialEq)]
pub enum RequestFamily {
    Rtsp,
    Http,
}

impl RequestFamily {
    pub fn parse(protocol: &[u8]) -> Option<Self> {
        let [a, b, c, d, b'/', major @ b'0'..=b'9', b'.', b'0'..=b'9'] = protocol else {
            return None;
        };
        let family = [*a, *b, *c, *d];
        if family.eq_ignore_ascii_case(b"RTSP") {
            Some(Self::Rtsp)
        } else if *major == b'1' && family.eq_ignore_ascii_case(b"HTTP") {
            Some(Self::Http)
        } else {
            None
        }
    }
}

#[derive(Clone, Copy)]
pub enum LinkInput {
    Request(RequestFamily),
    MainAudio,
    Frame,
    Keepalive {
        profile: u8,
        error: i32,
    },
    LowPower(bool),
    Screen {
        phase: u8,
        expected: u32,
        received: u32,
        error: i32,
    },
    Grace(u8),
    End {
        cause: EndCause,
        error: i32,
    },
}

impl LinkInput {
    pub fn apply(self, state: &mut LinkDiagnostics, at: u32) -> bool {
        let publish = matches!(self, LinkInput::Screen { phase: 1..=5, .. } | LinkInput::Grace(3 | 4) | LinkInput::End { .. });
        match self {
            Self::Request(family) => {
                #[cfg(any(target_os = "android", test))]
                if state.ongoing() { state.history.request(); }
                if family == RequestFamily::Rtsp {
                    state.rtsp_ms = Some(at);
                }
                state.control_ms = Some(at);
            }
            Self::MainAudio => state.main_audio(at),
            Self::Frame => state.frame(at),
            Self::Keepalive { profile, error } => state.keepalive(profile, error, at),
            Self::LowPower(enabled) => state.low_power(enabled),
            Self::Screen {
                phase,
                expected,
                received,
                error,
            } => {
                state.screen(phase, expected, received, error, at);
            }
            Self::Grace(kind) => state.grace(kind),
            Self::End { cause, error } => state.end(cause, error, at),
        }
        publish
    }
}

#[derive(Clone, Copy, Default)]
struct Screen {
    phase: u8,
    expected: i32,
    received: i32,
    error: i32,
}

impl Screen {
    fn is_fatal(self) -> bool {
        !matches!(self.error, 0 | -6753 | -6723)
    }
}

/// 단조 시계가 한 바퀴 도는 경계를 허용한다. 오래되거나 역순인 시각은 미상으로 남긴다.
fn age(now: u32, earlier: Option<u32>) -> i32 {
    earlier
        .and_then(|t| i32::try_from(now.wrapping_sub(t)).ok())
        .unwrap_or(-1)
}

struct TeardownEntry {
    activity: [i32; 4],
    control: [i32; 2],
    first: bool,
}

/// 회전할 수 있는 이전 파일은 공개 v1/v2 정수 열 전체를 가진 작은 진단 기록에 한정한다.
pub fn valid_record(bytes: &[u8]) -> bool {
    let Some(body) = bytes.strip_suffix(b"\n") else { return false };
    if bytes.len() > 768 { return false; }
    let count = if body.starts_with(b"v=1\n") { 19 } else if body.starts_with(b"v=2\n") { 28 } else { return false };
    let mut lines = body.split(|&b| b == b'\n');
    for key in FIELD_NAMES.iter().take(count) {
        let Some(value) = lines.next().and_then(|l| l.strip_prefix(key.as_bytes())?.strip_prefix(b"=")) else { return false };
        let negative = value.starts_with(b"-");
        let digits = value.strip_prefix(b"-").unwrap_or(value);
        if digits.is_empty() || digits.len()>10 { return false; }
        let n=digits.iter().try_fold(0u32, |n,b| if b.is_ascii_digit() {
            n.checked_mul(10)?.checked_add(u32::from(b.wrapping_sub(b'0')))
        } else { None });
        let Some(n) = n else { return false };
        if n > (i32::MAX as u32).saturating_add(u32::from(negative)) || (*key=="gen" && (negative||n==0)) { return false; }
    }
    lines.next().is_none()
}

pub struct LinkDiagnostics {
    #[cfg(any(target_os = "android", test))]
    history: history::Metadata,
    generation: i32,
    profile: u8,
    keepalive_error: i32,
    low_power: bool,
    pending_teardown: Option<TeardownEntry>,
    first_end: i32,
    first_end_error: i32,
    first_screen: Screen,
    first_screen_ms: Option<u32>,
    grace_counts: [i32; 4],
    first_ages: [i32; 4],
    real_end: i32,
    real_end_error: i32,
    real_ages: Option<[i32; 2]>,
    background_teardowns: i32,
    last_screen: Screen,
    rtsp_ms: Option<u32>,
    control_ms: Option<u32>,
    audio_ms: Option<u32>,
    frame_ms: Option<u32>,
    profile3_ms: Option<u32>,
}

impl LinkDiagnostics {
    pub fn new(generation: i32) -> Option<Self> {
        if generation <= 0 {
            return None;
        }
        Some(Self {
            #[cfg(any(target_os = "android", test))]
            history: history::Metadata::EMPTY,
            generation,
            profile: 0,
            keepalive_error: -1,
            low_power: false,
            pending_teardown: None,
            first_end: 0,
            first_end_error: -1,
            first_screen: Screen::default(),
            first_screen_ms: None,
            grace_counts: [0; 4],
            first_ages: [-1; 4],
            real_end: 0,
            real_end_error: -1,
            real_ages: None,
            background_teardowns: 0,
            last_screen: Screen::default(),
            rtsp_ms: None,
            control_ms: None,
            audio_ms: None,
            frame_ms: None,
            profile3_ms: None,
        })
    }

    /// 파서가 분리한 프로토콜 토큰만 받는다. 메서드, URL, 본문은 저장하지 않는다.
    pub fn request(&mut self, protocol: &[u8], at: u32) {
        if let Some(family) = RequestFamily::parse(protocol) {
            LinkInput::Request(family).apply(self, at);
        }
    }

    pub fn main_audio(&mut self, at: u32) {
        self.audio_ms = Some(at);
    }

    pub fn frame(&mut self, at: u32) {
        self.frame_ms = Some(at);
    }

    pub fn keepalive(&mut self, profile: u8, error: i32, at: u32) {
        if !(1..=3).contains(&profile) || self.real_end != 0 {
            return;
        }
        self.keepalive_error = error;
        if error == 0 && profile != self.profile {
            #[cfg(any(target_os = "android", test))]
            if profile == 3 { self.history.entered_idle(); }
            self.profile = profile;
            self.profile3_ms = (profile == 3).then_some(at);
        }
    }

    pub fn low_power(&mut self, enabled: bool) {
        self.low_power = enabled;
    }

    pub fn grace(&mut self, kind: u8) {
        if let Some(counter) = kind
            .checked_sub(1)
            .and_then(|k| self.grace_counts.get_mut(usize::from(k)))
        {
            *counter = counter.saturating_add(1);
        }
    }

    pub fn screen(&mut self, phase: u8, expected: u32, received: u32, error: i32, at: u32) {
        if !(1..=5).contains(&phase) {
            return;
        }
        let observation = Screen {
            phase,
            expected: i32::try_from(expected).unwrap_or(i32::MAX),
            received: i32::try_from(received).unwrap_or(i32::MAX),
            error,
        };
        if self.first_screen_ms.is_none() {
            self.first_screen = observation;
            self.first_screen_ms = Some(at);
        }
        if observation.is_fatal() || !self.last_screen.is_fatal() {
            self.last_screen = observation;
        }
    }

    fn control_ages(&self, now: u32) -> [i32; 2] {
        [age(now, self.control_ms), age(now, self.profile3_ms)]
    }

    /// 정상 활동은 메모리에서만 모으고 세션 종료 시 한 번 게시한다.
    pub fn final_evidence(&self) -> bool {
        self.first_end != 0 || self.first_screen_ms.is_some() || self.rtsp_ms.is_some()
            || self.audio_ms.is_some() || self.frame_ms.is_some() || self.grace_counts[0] != 0
    }

    fn activity_ages(&self, at: u32) -> [i32; 4] {
        [age(at, self.first_screen_ms), age(at, self.rtsp_ms),
         age(at, self.audio_ms), age(at, self.frame_ms)]
    }

    /// OEM 종료 결과는 진입보다 늦게 온다. 사이에 다른 종료·활동이 와도 해당 진입 시각의 값을 쓴다.
    pub fn teardown_begin(&mut self, at: u32) {
        if self.pending_teardown.is_none() && self.real_end == 0 {
            self.pending_teardown = Some(TeardownEntry { activity: self.activity_ages(at), control: self.control_ages(at), first: self.first_end == 0 });
        }
    }

    pub fn teardown_finished(&mut self, whole: bool) -> bool {
        let Some(entry) = self.pending_teardown.take() else { return false };
        let cause = if whole { EndCause::WholeTeardown } else { EndCause::StreamTeardown };
        if entry.first {
            self.first_end = cause as i32;
            self.first_end_error = 0;
            self.first_ages = entry.activity;
        }
        if whole {
            self.real_end = cause as i32;
            self.real_end_error = 0;
            self.real_ages = Some(entry.control);
        } else {
            self.background_teardowns = self.background_teardowns.saturating_add(1);
        }
        true
    }

    pub fn end(&mut self, cause: EndCause, error: i32, at: u32) {
        if self.real_end != 0 {
            return;
        }
        if self.first_end == 0 {
            self.first_end = cause as i32;
            self.first_end_error = error;
            self.first_ages = self.activity_ages(at);
        }
        if cause == EndCause::StreamTeardown {
            self.background_teardowns = self.background_teardowns.saturating_add(1);
        } else {
            self.real_end = cause as i32;
            self.real_end_error = error;
            self.real_ages = Some(self.control_ages(at));
        }
    }

    fn values(&self, now: u32) -> [i32; FIELD_COUNT] {
        let [tried, ok, fail, cancel] = self.grace_counts;
        let [screen_to_end, rtsp, audio, frame] = self.first_ages;
        let [control, ka3] = self.real_ages.unwrap_or_else(|| self.control_ages(now));
        let first = self.first_screen;
        let last = self.last_screen;
        [
            2,
            self.generation,
            i32::from(self.profile),
            self.keepalive_error,
            i32::from(self.low_power),
            self.first_end,
            self.first_end_error,
            i32::from(first.phase),
            first.expected,
            first.received,
            first.error,
            tried,
            ok,
            fail,
            cancel,
            screen_to_end,
            rtsp,
            audio,
            frame,
            self.real_end,
            self.real_end_error,
            self.background_teardowns,
            i32::from(last.phase),
            last.expected,
            last.received,
            last.error,
            control,
            ka3,
        ]
    }

    /// 워커가 한 번에 교체할 파일 본문. 성공 길이만 유효하며 마지막 줄에도 LF를 쓴다.
    pub fn encode(&self, now: u32, out: &mut [u8]) -> Option<usize> {
        let capacity = out.len();
        let mut rest = out;
        for (name, value) in FIELD_NAMES.iter().zip(self.values(now)) {
            let mut digits = [0u8; 11];
            rest = append(rest, name.as_bytes())?;
            rest = append(rest, b"=")?;
            rest = append(rest, decimal(value, &mut digits))?;
            rest = append(rest, b"\n")?;
        }
        Some(capacity.saturating_sub(rest.len()))
    }
}

fn append<'a>(out: &'a mut [u8], bytes: &[u8]) -> Option<&'a mut [u8]> {
    let (dest, rest) = out.split_at_mut_checked(bytes.len())?;
    // copy_from_slice의 길이 패닉 경로를 ARM 산출물에 남기지 않는다(G-ELF1).
    for (d, s) in dest.iter_mut().zip(bytes) {
        *d = *s;
    }
    Some(rest)
}

fn decimal(value: i32, buf: &mut [u8; 11]) -> &[u8] {
    let mut magnitude = value.unsigned_abs();
    let mut count = 0usize;
    let mut digits = buf.iter_mut().rev();
    for digit in digits.by_ref() {
        *digit = b'0'.wrapping_add((magnitude % 10) as u8);
        count = count.saturating_add(1);
        magnitude /= 10;
        if magnitude == 0 {
            break;
        }
    }
    if value < 0 {
        if let Some(sign) = digits.next() {
            *sign = b'-';
            count = count.saturating_add(1);
        }
    }
    buf.get(buf.len().saturating_sub(count)..).unwrap_or(&[])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn v2_initial_wire_row_has_exact_field_order_and_boundaries() -> Result<(), &'static str> {
        assert!(LinkDiagnostics::new(0).is_none());
        assert!(LinkDiagnostics::new(-1).is_none());
        let state = LinkDiagnostics::new(7).ok_or("gen")?;
        let expected = concat!(
            "v=2\ngen=7\nka_prof=0\nka_err=-1\nlp_neg=0\nfirst_end=0\nend_err=-1\n",
            "scr_phase=0\nscr_exp=0\nscr_got=0\nscr_err=0\n",
            "grace_try=0\ngrace_ok=0\ngrace_fail=0\ngrace_cancel=0\n",
            "dt_scr_end_ms=-1\ndt_rtsp_ms=-1\ndt_aud_ms=-1\ndt_scr_ms=-1\n",
            "real_end=0\nreal_end_err=-1\nbg_td_cnt=0\nlast_scr_phase=0\n",
            "last_scr_exp=0\nlast_scr_got=0\nlast_scr_err=0\ndt_http_ms=-1\ndt_ka3_ms=-1\n",
        )
        .as_bytes();
        let mut buf = [0xaa; 640];
        let (dest, guard) = buf.split_at_mut_checked(expected.len()).ok_or("capacity")?;
        assert_eq!(state.encode(0, dest), Some(expected.len()));
        assert_eq!(dest, expected);
        assert!(guard.iter().all(|&byte| byte == 0xaa));
        assert!(state.encode(0, dest.get_mut(1..).ok_or("short")?).is_none());
        Ok(())
    }

    #[test]
    fn cp26_partial_teardown_preserves_real_cause_and_latest_fatal_screen(
    ) -> Result<(), &'static str> {
        let mut state = LinkDiagnostics::new(17).ok_or("gen")?;
        state.keepalive(3, 0, 1);
        state.low_power(true);
        state.screen(5, 128, 0, -6753, 10);
        state.main_audio(12);
        state.frame(13);
        state.request(b"rtsp/1.0", 14);
        state.end(EndCause::StreamTeardown, 0, 15);
        state.end(EndCause::StreamTeardown, 0, 20);
        state.grace(1);
        state.grace(3);
        state.screen(2, 1024, 256, -6722, 30);
        state.screen(5, 128, 0, -6753, 31);
        state.screen(4, 128, 0, -6723, 32);
        assert_eq!(state.last_screen.phase, 2);
        assert_eq!(state.last_screen.expected, 1024);
        assert_eq!(state.last_screen.received, 256);
        assert_eq!(state.last_screen.error, -6722);
        state.screen(3, 0, 0, -6722, 33);
        state.request(b"HTTP/1.1", 80);
        state.end(EndCause::SessionDied, -6722, 100);
        state.end(EndCause::Disconnect, 0, 101);
        assert_eq!(
            state.values(1000),
            [
                2, 17, 3, 0, 1, 4, 0, 5, 128, 0, -6753, 1, 0, 1, 0, 5, 1, 3, 2, 2, -6722, 2, 3, 0,
                0, -6722, 20, 99,
            ]
        );
        Ok(())
    }

    #[test]
    fn failed_profile_transitions_and_non_requests_preserve_observed_times(
    ) -> Result<(), &'static str> {
        let mut state = LinkDiagnostics::new(1).ok_or("gen")?;
        state.request(b"hTtP/1.1", 0);
        for invalid in [
            b"HTTP/2.0".as_slice(),
            b"RTSP/1.x",
            b"HTTP/1.10",
            b"POST /feedback",
            b"",
        ] {
            state.request(invalid, 15);
        }
        state.keepalive(3, -1, 1);
        assert_eq!(state.control_ages(20), [20, -1]);
        state.keepalive(3, 0, 4);
        state.keepalive(2, -1, 5);
        state.keepalive(3, 0, 8);
        state.request(b"RtSp/2.0", 12);
        assert_eq!(state.control_ages(20), [8, 16]);
        state.keepalive(2, 0, 20);
        assert_eq!(state.control_ages(20), [8, -1]);
        state.keepalive(3, 0, 24);
        state.end(EndCause::WholeTeardown, 0, 25);
        assert_eq!(state.real_end, 3);
        assert_eq!(state.first_end, 3);
        assert_eq!(state.real_ages, Some([13, 1]));
        assert_eq!(age(5, Some(u32::MAX)), 6);
        assert_eq!(age(0, Some(1)), -1);
        Ok(())
    }

    #[test]
    fn teardown_result_uses_observations_at_entry_even_if_disconnect_overtakes_it() -> Result<(), &'static str> {
        let mut link = LinkDiagnostics::new(7).ok_or("gen")?;
        link.request(b"RTSP/1.0", 100);
        link.main_audio(105);
        link.teardown_begin(125);
        link.request(b"HTTP/1.1", 129);
        link.end(EndCause::Disconnect, -20, 130);
        link.teardown_finished(false);
        assert_eq!(link.first_end, 4);
        assert_eq!(link.real_end, 1);
        assert_eq!(link.first_ages, [-1, 25, 20, -1]);
        assert_eq!(link.real_ages, Some([1, -1]));
        assert_eq!(link.background_teardowns, 1);
        Ok(())
    }

    #[test]
    fn wire_int_extremes_and_saturating_counters() -> Result<(), &'static str> {
        let mut state = LinkDiagnostics::new(i32::MAX).ok_or("gen")?;
        state.grace_counts = [i32::MAX; 4];
        for kind in [0, 1, 2, 3, 4, 5] {
            state.grace(kind);
        }
        state.background_teardowns = i32::MAX;
        state.end(EndCause::StreamTeardown, 0, 4);
        state.end(EndCause::Disconnect, i32::MIN, 5);
        state.screen(2, u32::MAX, u32::MAX, -6722, 10);
        state.screen(5, 5, 1, -99, 20);
        state.screen(4, 9, 0, -6723, 30);
        assert_eq!(state.first_screen.expected, i32::MAX);
        assert_eq!(state.first_screen.received, i32::MAX);
        assert_eq!(state.last_screen.error, -99);
        assert_eq!(state.grace_counts, [i32::MAX; 4]);
        assert_eq!(state.background_teardowns, i32::MAX);
        let mut buf = [0; 768];
        let size = state.encode(100, &mut buf).ok_or("wire")?;
        let row = core::str::from_utf8(buf.get(..size).ok_or("size")?).map_err(|_| "utf8")?;
        assert!(row.contains("gen=2147483647\n"));
        assert!(row.contains("real_end_err=-2147483648\n"));
        assert!(row.ends_with("dt_ka3_ms=-1\n"));
        Ok(())
    }
}
