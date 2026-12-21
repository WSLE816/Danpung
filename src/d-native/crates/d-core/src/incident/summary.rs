// SPDX-License-Identifier: GPL-3.0-or-later
//! Bounded, label-only observations. A resumed callback is evidence from
//! that stage of the pipeline, never proof of visible video or audible PCM.
use super::Cause;
use std::{
    fmt::Write,
    sync::{
        atomic::{AtomicU32, Ordering},
        Mutex,
    },
    time::Instant,
};

pub(super) const FOLLOW_MS: u32 = 15_000;

pub(super) const DISPATCH: &[u8] = b"Failed to dispatch message of type 32789 size=4";
pub(super) const CODEC: &[u8] = b"[GalMediaCodec]GalMediaCodec() - create ERROR";
pub(super) const XRUN: &[u8] = b"xrun v=1 active=1";

pub(super) fn cp_retry(msg: &[u8]) -> bool {
    let msg = msg.strip_prefix(b" ").unwrap_or(msg);
    let Some(body) = msg.strip_prefix(b"[TccCarPlayAudioTinyALSA] ") else {
        return false;
    };
    let body = body
        .strip_prefix(b"TccCarPlayAudioTinyALSA_ThreadPlayback() : ")
        .unwrap_or(body);
    matches!(
        body,
        b"pcm_write failed retry(0)" | b"pcm_write failed retry(1)"
    )
}

pub(crate) fn signal(tag: &[u8], msg: &[u8]) -> Option<&'static str> {
    let msg = msg.strip_suffix(b"\n").unwrap_or(msg);
    let msg = msg.strip_suffix(b"\r").unwrap_or(msg);
    Some(match tag {
        b"DanpungPCM" if msg == XRUN => "pcm_xrun",
        b"GalReceiver" => match msg {
            DISPATCH => "dispatch32789",
            CODEC => "codec_create_error",
            b"[VideoSink]resumed Renderer" => "renderer_resumed",
            b"[GalMediaCodec]flush()" => "codec_flush",
            b"[GalMediaCodec]stop()" => "codec_stop",
            b"[AudioPlayer]OnStart streamType=3" => "media_start",
            b"[PcmPlayThread]run - start StreamType=3,mShouldQuit=0" => "media_thread_start",
            b"[PcmPlayThread]run - stop , StreamType=3" => "media_thread_stop",
            b"[AudioPlayer]OnStop streamType=3" => "media_stop",
            b"[AudioPlayer]OnStart streamType=14" => "nav_audio_start",
            b"[PcmPlayThread]run - start StreamType=14,mShouldQuit=0" => "nav_thread_start",
            b"[PcmPlayThread]run - stop , StreamType=14" => "nav_thread_stop",
            b"[AudioPlayer]OnStop streamType=14" => "nav_audio_stop",
            _ if msg
                .strip_prefix(b"initServer() - listen server socket ok - ")
                .is_some_and(|rc| rc.trim_ascii_start() == b"0") =>
            {
                "tcp_listen"
            }
            _ if msg
                .strip_prefix(b"runWirelessListenThread() - accepted ok: ")
                .is_some_and(|fd| {
                    let fd = fd.trim_ascii_start();
                    !fd.is_empty() && fd.len() <= 7 && fd.iter().all(u8::is_ascii_digit)
                }) =>
            {
                "tcp_accept"
            }
            _ => match crate::logd::milestone(msg)? {
                b"decoder" => "video_decoder",
                b"surface" => "video_surface",
                b"config" => "video_config",
                b"play" => "video_play",
                b"stop" => "video_stop",
                b"shutdown" => "video_shutdown",
                b"focus1" => "video_focus1",
                b"focus2" => "video_focus2",
                _ => return None,
            },
        },
        b"AAProjection" => match msg {
            b"GalConnectionSession : guidanceStreamCallback = true" => "guidance_start",
            b"GalConnectionSession : guidanceStreamCallback = false" => "guidance_stop",
            b"AudioFocusManager : ==> startAudio, AANAVI(18)" => "nav_focus_start",
            b"AudioFocusManager : ==> endAudio, AANAVI(18)" => "nav_focus_stop",
            b"AudioFocusManager : canPhonePlay = true" => "phone_play_allowed",
            b"AudioFocusManager : canPhonePlay = false" => "phone_play_blocked",
            b"GalConnectionSession : Wireless << setGpmStatus: 6" => "aa_connected",
            b"WifiTransport : onDisconnectedCallback call onDisconnected" => "wifi_down",
            b"WifiTransport : onConnectedCallback call onConnected" => "wifi_up",
            _ => return None,
        },
        b"CarPlayService" => match msg {
            b"[ CarPlayService ] onScreenStarted()" => "cp_screen_start",
            b"[ CarPlayService ] onScreenStopped()" => "cp_screen_stop",
            b"[ CarPlayService ] onScreenTimeout()" => "cp_screen_timeout",
            s if s.starts_with(b"[ CarPlayService ] onAudioStreamStart() : streamType(") => {
                "cp_audio_start"
            }
            s if s.starts_with(b"[ CarPlayService ] onAudioStreamStop() : streamType(") => {
                "cp_audio_stop"
            }
            _ => return None,
        },
        b"TccCarPlay" if cp_retry(msg) => "cp_pcm_retry",
        b"DanpungClimate" => {
            if msg.starts_with(b"climbridge v=1 side=dcore stage=hello rc=0 n=") {
                "climate_ready"
            } else if msg.starts_with(b"climbridge v=1 side=dcore stage=retry rc=-1 n=") {
                "climate_retry"
            } else {
                return None;
            }
        }
        _ => return None,
    })
}

#[derive(Clone, Copy)]
struct Count {
    label: &'static str,
    n: u32,
    first: u32,
    last: u32,
    gap: u32,
}

// Keys can only come from the two static dictionaries (signal, Cause).
// An input flood cannot grow this vector with a new string on every line.
#[derive(Default)]
pub(super) struct Samples(Vec<Count>);

impl Samples {
    pub(super) fn add(&mut self, label: &'static str, offset: u32) {
        if let Some(row) = self.0.iter_mut().find(|r| r.label == label) {
            row.n = row.n.saturating_add(1);
            row.gap = row.gap.max(offset.abs_diff(row.last));
            row.last = offset;
        } else {
            self.0.push(Count {
                label,
                n: 1,
                first: offset,
                last: offset,
                gap: 0,
            });
        }
    }

    // pre times are ages from trigger, post times are elapsed from trigger.
    // Gap is between log observations, not a transport or device latency.
    pub(super) fn append(&self, text: &mut String, phase: &str) {
        for row in &self.0 {
            let _ = writeln!(
                text,
                "{phase}.{}={},{},{},{}",
                row.label, row.n, row.first, row.last, row.gap
            );
        }
    }
}

pub(super) struct Follow {
    pub(super) start: Instant,
    pub(super) origin: u32,
    samples: Mutex<Samples>,
    stop_ms: AtomicU32,
}

impl Follow {
    pub(super) fn new(origin: u32) -> Self {
        Self {
            origin,
            start: Instant::now(),
            samples: Mutex::new(Samples(Vec::with_capacity(64))),
            stop_ms: AtomicU32::new(FOLLOW_MS),
        }
    }

    fn elapsed(&self) -> u32 {
        self.start.elapsed().as_millis().min(u128::from(FOLLOW_MS)) as u32
    }

    /// A reader reset ends observation even while the worker is saving
    /// the first file. Never report full coverage across ACC changes.
    pub(super) fn stop(&self) {
        self.stop_ms.store(self.elapsed(), Ordering::Release);
    }

    pub(super) fn observe(&self, now: u32, signal: Option<&'static str>, cause: Option<Cause>) {
        let offset = now.wrapping_sub(self.origin);
        if offset >= FOLLOW_MS || (signal.is_none() && cause.is_none()) {
            return;
        }
        // Only the worker draining this exact summary can contend. DHealth
        // does not wait on it, even if a subsequent storage operation stalls.
        if let Ok(mut samples) = self.samples.try_lock() {
            if let Some(mark) = signal {
                samples.add(mark, offset);
            }
            if let Some(name) = cause
                .map(|c| c.labels().0)
                .filter(|&name| Some(name) != signal)
            {
                samples.add(name, offset);
            }
        }
    }

    pub(super) fn finish(&self) -> Option<String> {
        let elapsed = self.elapsed().min(self.stop_ms.load(Ordering::Acquire));
        let mut samples = self.samples.lock().ok()?;
        let summary = std::mem::take(&mut *samples);
        drop(samples);
        if summary.0.is_empty() {
            return None;
        }
        let mut text = format!(
            "post_complete={}\npost_elapsed_ms={elapsed}\n",
            u8::from(elapsed == FOLLOW_MS)
        );
        summary.append(&mut text, "post");
        Some(text)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn followup_stops_at_deadline_without_wrapping_or_untrusted_output() {
        let start = u32::MAX - 4;
        let f = Follow::new(start);
        f.observe(start.wrapping_sub(1), Some("stale"), None);
        f.observe(start, Some("video_play"), Some(Cause::AaVideo("play")));
        f.observe(start.wrapping_add(20), Some("video_play"), None);
        f.observe(start.wrapping_add(14_999), Some("video_play"), None);
        f.observe(start.wrapping_add(15_000), Some("late"), None);
        f.observe(
            start.wrapping_add(530),
            Some("cp_screen_timeout"),
            Some(Cause::CpTimeout),
        );
        let s = f.finish().unwrap();
        assert!(s.contains("post.video_play=3,0,14999,14979\n"));
        assert!(s.contains("post.aa_video_restarts=1,0,0,0\n"));
        assert!(s.contains("post.cp_screen_timeout=1,530,530,0\n"));
        assert!(!s.contains("stale") && !s.contains("post.late"));
        assert!(f.finish().is_none());
    }

    #[test]
    fn pcm_codec_and_carplay_audio_failures_are_scoped() {
        let mut d = super::super::detect::Detector::default();
        for (tag, level, msg) in [
            ("Other", 4, "xrun v=1 active=1"),
            ("DanpungPCM", 4, "xrun v=1 active=0"),
            ("DanpungPCM", 4, "xrun v=1 active=1 unexpected"),
            ("DanpungPCM", 3, "xrun v=1 active=1"),
            (
                "GalReceiver",
                4,
                "[GalMediaCodec]GalMediaCodec() - create ERROR",
            ),
            ("GalReceiver", 6, "[AudioPlayer] wav header Write failed"),
        ] {
            assert_eq!(
                d.observe(tag.as_bytes(), level, 12, msg.as_bytes(), 123),
                None
            );
        }
        assert_eq!(
            d.observe(b"DanpungPCM", 4, 12, XRUN, 124),
            Some(Cause::PcmXrun)
        );
        assert_eq!(
            d.observe(b"GalReceiver", 6, 12, CODEC, 125),
            Some(Cause::AaCodec)
        );
        let retry = b" [TccCarPlayAudioTinyALSA] TccCarPlayAudioTinyALSA_ThreadPlayback() : pcm_write failed retry(1)";
        for n in 1..=4 {
            assert_eq!(
                d.observe(b"TccCarPlay", 6, 43, retry, 500 * n),
                (n == 4).then_some(Cause::CpAudio)
            );
        }
        assert_eq!(
            signal(b"GalReceiver", b"[VideoSink]playbackStart() private"),
            None
        );
    }
}
