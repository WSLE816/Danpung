// SPDX-License-Identifier: GPL-3.0-or-later
//! Evidence of an abnormal transition, not a diagnosis of the phone or car.
//! Do not look for generic E/F, disconnect, focus, or playback-stop messages.
//! These are routine during a handoff, ACC changes, and user cancellation.
use crate::logd;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Cause {
    AaVideo(&'static str),
    AaCodec,
    AaGuard,
    AaController,
    ClimateBridge,
    AaListen,
    AaPing,
    CpVideo,
    CpTimeout,
    CpFailed,
    CpTransport,
    CpAudio,
    PcmXrun(crate::supervisor::Xrun),
    NativeLoad(&'static str, &'static str),
    JavaCrash(&'static str),
    NativeCrash(&'static str, &'static str),
    NotResponding(&'static str),
}

impl Cause {
    // Only bounded, compile-time labels. Never concatenate an exception
    // message, command line or log tag into the unmasked incident header.
    pub(super) fn labels(self) -> (&'static str, &'static str, &'static str) {
        match self {
            Self::AaVideo(kind) => ("aa_video_restarts", "aa", kind),
            Self::AaCodec => ("aa_codec_failure", "aa", "create_error"),
            Self::AaGuard => ("aa_control_guard", "aa", "aactl_13"),
            Self::AaController => ("aa_control_failure", "aa", "controller"),
            Self::ClimateBridge => ("climate_bridge_restarts", "climate", "binder_retry"),
            Self::AaListen => ("aa_listener_failed", "aa", "listener"),
            Self::AaPing => ("aa_ping_timeout", "aa", "ping"),
            Self::CpVideo => ("cp_screen_restarts", "carplay", "screen_start"),
            Self::CpTimeout => ("cp_screen_timeout", "carplay", "screen_timeout"),
            Self::CpFailed => ("cp_session_failed", "carplay", "session"),
            Self::CpTransport => ("cp_transport_failed", "carplay", "transport"),
            Self::CpAudio => ("cp_pcm_write_failures", "carplay", "pcm_retry"),
            Self::PcmXrun(_) => ("pcm_xrun", "audio", "active_xrun"),
            Self::NativeLoad(component, kind) => ("native_module_failed", component, kind),
            Self::JavaCrash(component) => ("projection_java_crash", component, "fatal_exception"),
            Self::NativeCrash(component, signal) => ("projection_native_crash", component, signal),
            Self::NotResponding(component) => ("projection_not_responding", component, "anr"),
        }
    }
}

#[derive(Clone, Copy, Default)]
struct Burst {
    pid: i32,
    times: [u32; 3],
    count: u8,
}

impl Burst {
    // Independent sliding windows per milestone. Decoder, config, surface and
    // play in one normal startup are four different observations, not a loop.
    fn repeated(&mut self, pid: i32, ms: u32) -> bool {
        if self.pid != pid || ms.wrapping_sub(self.times[2]) > 10_000 {
            self.pid = pid;
            self.count = 0;
        }
        if self.count != 0 && ms.wrapping_sub(self.times[2]) < 100 {
            return false;
        }
        let repeated = self.count == 3 && ms.wrapping_sub(self.times[0]) <= 10_000;
        self.times = [self.times[1], self.times[2], ms];
        self.count = (self.count + 1).min(3);
        repeated
    }
}

#[derive(Default)]
pub(super) struct Detector {
    shutdown: super::AaShutdown,
    play: Burst,
    decoder: Burst,
    surface: Burst,
    config: Burst,
    cp_start: Burst,
    cp_stall: Burst,
    cp_audio: Burst,
    bridge: Burst,
}

fn contains_ascii(text: &[u8], word: &[u8]) -> bool {
    text.windows(word.len().max(1))
        .any(|s| s.eq_ignore_ascii_case(word))
}

impl Detector {
    pub fn observe(
        &mut self,
        tag: &[u8],
        level: u8,
        pid: i32,
        msg: &[u8],
        ms: u32,
    ) -> Option<Cause> {
        let msg = msg.strip_suffix(b"\n").unwrap_or(msg);
        let msg = msg.strip_suffix(b"\r").unwrap_or(msg);
        if pid <= 0 {
            return None;
        }
        if self.shutdown.observe(tag, pid, msg, ms) {
            return None;
        }
        // A stock ping warning can be one kernel record with two lines.
        // No other detector is allowed to consume multiline messages.
        if tag == b"AAProjection" && super::summary::aa_ping(msg) {
            return Some(Cause::AaPing);
        }
        if msg.contains(&b'\n') {
            return None;
        }
        match tag {
            b"DanpungPCM" if (4..=6).contains(&level) => {
                crate::supervisor::Xrun::parse(msg).map(Cause::PcmXrun)
            }
            b"GalReceiver" if (4..=6).contains(&level) => {
                if level >= 5 && msg == super::summary::CODEC {
                    return Some(Cause::AaCodec);
                }
                if logd::listen_failure(msg) {
                    return Some(Cause::AaListen);
                }
                if level != 4 {
                    return None;
                }
                let (series, kind) = match logd::milestone(msg)? {
                    b"play" => (&mut self.play, "play"),
                    b"decoder" => (&mut self.decoder, "decoder"),
                    b"config" => (&mut self.config, "config"),
                    b"surface" => (&mut self.surface, "surface"),
                    _ => return None,
                };
                series.repeated(pid, ms).then_some(Cause::AaVideo(kind))
            }
            b"DanpungLane" if level == 4 => logd::control_failure(msg).map(|event| {
                if event == 13 {
                    Cause::AaGuard
                } else {
                    Cause::AaController
                }
            }),
            b"DanpungClimate" => {
                let n = msg.strip_prefix(b"climbridge v=1 side=dcore stage=retry rc=-1 n=")?;
                if n.is_empty() || n.len() > 10 || !n.iter().all(u8::is_ascii_digit) {
                    return None;
                }
                self.bridge
                    .repeated(pid, ms)
                    .then_some(Cause::ClimateBridge)
            }
            b"ActivityManager" if level >= 6 => {
                let package = msg
                    .strip_prefix(b"ANR in ")?
                    .split(|b| b.is_ascii_whitespace())
                    .next()?;
                crate::health::incident_app(std::str::from_utf8(package).ok()?)
                    .map(Cause::NotResponding)
            }
            b"CarPlayService" => match msg {
                b"[ CarPlayService ] onScreenStarted()" => {
                    self.cp_start.repeated(pid, ms).then_some(Cause::CpVideo)
                }
                b"[ CarPlayService ] onScreenTimeout()" => Some(Cause::CpTimeout),
                s if s.starts_with(b"[ CarPlayService ] onSessionFailed()") => {
                    Some(Cause::CpFailed)
                }
                _ => None,
            },
            b"CarPlay_" | b"TccCarPlay" => {
                if tag == b"TccCarPlay" && super::summary::cp_retry(msg) {
                    return self.cp_audio.repeated(pid, ms).then_some(Cause::CpAudio);
                }
                // A transient timeout may be recovered by the CP screen guard.
                if contains_ascii(msg, b"screen stream timeout - ") {
                    return self.cp_stall.repeated(pid, ms).then_some(Cause::CpTimeout);
                }
                if contains_ascii(msg, b"sender went dead. stopping.")
                    || (contains_ascii(msg, b"keep")
                        && matches!(logd::cp_link_event(tag, msg), Some((9 | 16, _))))
                {
                    return Some(Cause::CpTransport);
                }
                None
            }
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const PLAY: &[u8] = b"[VideoSink]playbackStart()";
    const CP: &[u8] = b"[ CarPlayService ] onScreenStarted()";
    const CONTROL: &[u8] = b"dp src=aa aactl v=1 seq=25 ev=13 a=6 b=4 c=4731 d=3801";
    #[test]
    fn only_the_stock_numeric_continuation_can_extend_a_ping_frame() {
        let head = "GalReceiver : AA ping timed out!! [3000]ms has been passed.";
        let tail = "mTimeoutChecker mLastPingSentTimeMs =3338613";
        let full = format!("{head}\n{tail}");
        let mut detector = Detector::default();
        let mut check = |tag: &str, pid, msg: &str| {
            detector.observe(tag.as_bytes(), 5, pid, msg.as_bytes(), 100)
        };
        for frame in [head.to_owned(), full.clone(), format!("{head}\r\n{tail}\r\n")] {
            assert_eq!(check("AAProjection", 8, &frame), Some(Cause::AaPing));
        }
        for frame in [
            format!("{full} secret"), format!("{head}\n{tail}\n{tail}"),
            format!("{head}\nunrelated"), full.replace("3338613", "-1"),
            full.replace("3000", "3x"), full.replace("3000", ""),
            full.replace("3338613", "99999999999999999999"),
            format!("other\n{head}"), format!("{head} extra"),
        ] {
            assert_eq!(check("AAProjection", 8, &frame), None);
        }
        assert_eq!(check("AAProjection", 0, &full), None);
        assert_eq!(check("GalReceiver", 8, &full), None);
    }

    #[test]
    fn reported_cadence_works_without_any_climate_messages_or_touch() {
        for (tag, row, issue) in [
            (b"GalReceiver".as_slice(), PLAY, Cause::AaVideo("play")),
            (b"CarPlayService", CP, Cause::CpVideo),
        ] {
            let mut d = Detector::default();
            for (i, delta) in [0, 1183, 2116, 4731, 6064].into_iter().enumerate() {
                assert_eq!(
                    d.observe(tag, 4, 113, row, 3_600_000 + delta),
                    (i >= 3).then_some(issue)
                );
            }
        }
    }

    #[test]
    fn native_line_endings_and_activity_manager_package_boundaries() {
        let mut d = Detector::default();
        for (i, suffix) in [b"".as_slice(), b"\n", b"\r\n", b"\n"]
            .into_iter()
            .enumerate()
        {
            let line = [PLAY, suffix].concat();
            let issue = d.observe(b"GalReceiver", 4, 9, &line, 1000 * i as u32);
            assert_eq!(issue, (i == 3).then_some(Cause::AaVideo("play")));
        }
        for msg in [
            b"ANR in com.google.android.projection.sink.other".as_slice(),
            b"ANR in com.example.other (app)",
            b"Force stopping com.mnsoft.navi",
        ] {
            assert_eq!(d.observe(b"ActivityManager", 6, 9, msg, 1000), None);
        }
        assert_eq!(
            d.observe(
                b"ActivityManager",
                6,
                9,
                b"ANR in com.daudio.app.dipo (app)",
                1001
            ),
            Some(Cause::NotResponding("carplay"))
        );
        assert_eq!(
            d.observe(b"ActivityManager", 6, 9, b"ANR in com.mnsoft.navi\n", 1001),
            Some(Cause::NotResponding("navigation"))
        );
    }

    #[test]
    fn startup_duplicates_focus_audio_handoffs_and_ordinary_errors_do_not_trigger() {
        let mut d = Detector::default();
        for ms in (0..=20000).step_by(200) {
            for msg in [
                b"[VideoSink]setVideoFocus() focusMode=1".as_slice(),
                b"[VideoSink]setVideoFocus() focusMode=2",
                b"[AudioSink]playbackStart()",
                b"Failed to dispatch message of type 32789 size=4",
                b"[VideoSink]playbackStop()",
                b"runWirelessListenThread() - accept failed: -1",
            ] {
                assert_eq!(d.observe(b"GalReceiver", 4, 12, msg, ms), None);
            }
        }
        for pid in [25, 26] {
            for ms in [0, 0, 0, 0, 1000, 5000, 10001] {
                for msg in [
                    PLAY,
                    b"[VideoSink]setSurface()",
                    b"[VideoSink]handleCodecConfig()",
                    b"[GalMediaCodec] GalMediaCodec() - start name:video/avc,type=1,encoder=0",
                ] {
                    assert_eq!(d.observe(b"GalReceiver", 4, pid, msg, ms), None);
                }
            }
        }
        for s in [
            b"[ CarPlayService ] onSessionFinalized()".as_slice(),
            b"[ CarPlayService ] onScreenStopped()",
        ] {
            assert_eq!(d.observe(b"CarPlayService", 4, 11, s, 0), None);
        }
    }

    #[test]
    fn repeated_bridge_recovery_and_internal_controller_errors_are_specific() {
        let mut d = Detector::default();
        for (i, at) in [0, 220, 1200, 2750].into_iter().enumerate() {
            let msg = format!("climbridge v=1 side=dcore stage=retry rc=-1 n={i}");
            assert_eq!(
                d.observe(b"DanpungClimate", 4, 8, msg.as_bytes(), at),
                (i == 3).then_some(Cause::ClimateBridge)
            );
        }
        for (fields, internal) in [
            ("ev=2 a=1 b=0 c=0 d=0", false),
            ("ev=2 a=8 b=0 c=0 d=0", true),
            ("ev=12 a=3 b=10 c=9 d=0", true),
            ("ev=9 a=1 b=4 c=0 d=15", true),
            ("ev=9 a=1 b=4 c=0 d=8", false),
            ("ev=9 a=1 b=4 c=0 d=16", false),
        ] {
            let msg = format!("dp src=aa aactl v=1 seq=20 {fields}");
            assert_eq!(
                d.observe(b"DanpungLane", 4, 8, msg.as_bytes(), 1),
                internal.then_some(Cause::AaController)
            );
        }
    }

    #[test]
    fn exact_guard_and_listener_failures_only() {
        let mut d = Detector::default();
        assert_eq!(
            d.observe(b"DanpungLane", 4, 5, CONTROL, 1),
            Some(Cause::AaGuard)
        );
        for msg in [
            b"dp src=aa aactl v=1 seq=25 ev=13 a=1 b=4 c=3 d=0".as_slice(),
            b"dp src=aa aactl v=1 seq=25 ev=13 a=2 b=2 c=0 d=0",
            b"dp src=aa aactl v=1 seq=25 ev=13 a=6 b=4 c=0 d=0 extra",
            b"dp src=aa aactl v=1 seq=25 ev=13 a=6 b=1 c=0 d=0",
            b"dp src=aa aactl v=1 seq=25 ev=13 a=6 b=4 c=0 d=0\nextra",
        ] {
            assert_eq!(d.observe(b"DanpungLane", 4, 5, msg, 1), None);
        }
        assert_eq!(
            d.observe(
                b"GalReceiver",
                6,
                8,
                b"initServer() - bind server socket failed -2",
                1
            ),
            Some(Cause::AaListen)
        );
        assert_eq!(
            d.observe(
                b"AAProjection",
                5,
                8,
                b"GalReceiver : AA ping timed out!! [12]",
                10
            ),
            Some(Cause::AaPing)
        );
        assert_eq!(
            d.observe(b"TccCarPlay", 4, 12, b"Screen stream timeout - body", 210),
            None
        );
        assert_eq!(
            d.observe(b"TccCarPlay", 4, 12, b"Sender went dead. Stopping.", 220),
            Some(Cause::CpTransport)
        );
    }
}
