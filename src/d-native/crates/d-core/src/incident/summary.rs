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

fn unsigned(raw: &[u8], max: i64) -> bool {
    !raw.is_empty() && raw.len() <= 19 && raw.iter().all(u8::is_ascii_digit)
        && std::str::from_utf8(raw).ok().and_then(|s| s.parse::<i64>().ok())
            .is_some_and(|n| n <= max)
}

// The caller removes one terminal line ending. V039/V040 append the last
// transmission time inside the same logger_entry. A line-based reader may
// instead deliver only the warning. Never collect the raw timestamp here.
pub(super) fn aa_ping(msg: &[u8]) -> bool {
    let Some(body) = msg.strip_prefix(b"GalReceiver : AA ping timed out!! [") else {
        return false;
    };
    let mut lines = body.split(|&b| b == b'\n');
    let first = lines.next().unwrap_or_default();
    let first = first.strip_suffix(b"\r").unwrap_or(first);
    let suffix = b"]ms has been passed.";
    let Some(timeout) = first.strip_suffix(suffix).or_else(|| first.strip_suffix(b"]")) else {
        return false;
    };
    if !unsigned(timeout, i64::from(i32::MAX)) {
        return false;
    }
    let Some(second) = lines.next() else { return true };
    first.ends_with(suffix) && lines.next().is_none()
        && second.strip_prefix(b"mTimeoutChecker mLastPingSentTimeMs =")
            .is_some_and(|ms| unsigned(ms, i64::MAX))
}

pub(super) type Sample = (&'static str, Option<u32>);

// The access point's own view of its clients, for every phone and not only the
// one running AA. The address in the row is never read. WifiMonitor repeats
// the same transitions and must not be counted again.
fn access_point(msg: &[u8]) -> Option<&'static str> {
    let msg = msg.trim_ascii_end();
    Some(match crate::logd::cp_link_event(b"hostapd", msg) {
        Some((13, _)) => "wifi_peer_down",
        Some((14, _)) => "wifi_peer_up",
        Some((15, _)) => "wifi_ap_down",
        Some((17, _)) => "wifi_missing_acks",
        Some((18, _)) => "wifi_inactive",
        _ if msg.ends_with(b" IEEE 802.11: disassociated") => "wifi_disassociated",
        _ if msg.ends_with(b": Deauthenticate all stations") => "wifi_deauth_all",
        _ => return None,
    })
}

pub(super) fn sample(tag: &[u8], msg: &[u8]) -> Option<Sample> {
    if tag == b"hostapd" {
        return access_point(msg).map(|label| (label, None));
    }
    if tag != b"DanpungExistingAp" {
        return signal(tag, msg).map(|label| (label, None));
    }
    let msg = msg.strip_suffix(b"\n").unwrap_or(msg);
    let msg = msg.strip_suffix(b"\r").unwrap_or(msg);
    let (event, ms) = std::str::from_utf8(msg).ok()?.split_once(" ms=")?;
    if ms.len() > 5 || !ms.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let ms = ms.parse::<u32>().ok()?;
    let label = match event {
        "aapcm v=1 ev=1" => "aa_pcm_joined",
        "aapcm v=1 ev=2" => "aa_pcm_wait_expired",
        "aapcm v=1 ev=3" => "aa_pcm_interrupted",
        "aapcm v=1 ev=4" => "aa_pcm_replaced",
        _ if ms >= 100 => {
            let (name, code) = event.split_once(" v=1 ev=")?;
            if !matches!(code, "1" | "2" | "3" | "4") {
                return None;
            }
            match name {
                "aafocus" => "aa_focus_call_slow",
                "aapriority" if code != "4" => "aa_focus_priority_slow",
                _ => return None,
            }
        }
        _ => return None,
    };
    Some((label, Some(ms)))
}

pub(super) fn cp_retry(msg: &[u8]) -> bool {
    let msg = msg.strip_prefix(b" ").unwrap_or(msg);
    let Some(body) = msg.strip_prefix(b"[TccCarPlayAudioTinyALSA] ") else {
        return false;
    };
    let body = body
        .strip_prefix(b"TccCarPlayAudioTinyALSA_ThreadPlayback() : ")
        .unwrap_or(body);
    crate::is_one_of(body, &[b"pcm_write failed retry(0)", b"pcm_write failed retry(1)"])
}

// OEM display callbacks may precede a radio timeout by many seconds.
// Return only event code and numeric detail. Never copy a Surface token.
pub(crate) fn cp_display(body: &[u8]) -> Option<(i32, i32, &'static str)> {
    Some(match body {
        part if part == b"hideDisplay()" => (16, 0, "cp_hide"),
        part if part == b"onNotifyDecodeFailure() : type(1)" => (17, 1, "cp_decode_1"),
        part if part == b"onNotifyDecodeFailure() : type(2)" => (17, 2, "cp_decode_2"),
        part if part == b"onNotifyDecodeFailure() : type(3)" => (17, 3, "cp_decode_3"),
        _ => {
            let token = body.strip_prefix(b"showDisplay() : Surface(name=null)/@0x")?;
            if !(1..=8).contains(&token.len()) || !token.iter().all(u8::is_ascii_hexdigit) {
                return None;
            }
            (16, 1, "cp_show")
        }
    })
}

pub(crate) fn signal(tag: &[u8], msg: &[u8]) -> Option<&'static str> {
    let msg = msg.strip_suffix(b"\n").unwrap_or(msg);
    let msg = msg.strip_suffix(b"\r").unwrap_or(msg);
    Some(match tag {
        part if part == b"DanpungPCM" && crate::supervisor::Xrun::parse(msg).is_some() => "pcm_xrun",
        part if part == b"DanpungLane" => return crate::logd::aa_sync_signal(msg),
        part if part == b"dalvikvm" && msg == b"Verifier rejected class Lcom/daudio/app/dipo/telechips/CarPlayService;" => "cp_service_rejected",
        part if part == b"AndroidRuntime" && crate::is_one_of(msg, &[
            b"java.lang.VerifyError: com/daudio/app/dipo/telechips/CarPlayService",
            b"java.lang.VerifyError: com.daudio.app.dipo.telechips.CarPlayService",
        ]) => "cp_service_rejected",
        part if part == b"ActivityManager" => match msg.strip_prefix(b"Start proc ")? {
            s if s.starts_with(b"com.google.android.projection.sink for ") => "aa_process_start",
            s if s.starts_with(b"com.android.bluetooth for ") => "bt_process_start",
            _ => return None,
        },
        part if part == b"BTCMService" => match msg {
            part if part == b"<> mbtcmReceiver::: ACTION_STATE_CHANGED 12" => "bt_adapter_on",
            part if part == b"Bluetooth Connection Manager Service is ready" => "bt_service_ready",
            _ => return None,
        },
        part if part == b"GalReceiver" => match msg {
            DISPATCH => "dispatch32789",
            CODEC => "codec_create_error",
            part if part == b"[VideoSink]resumed Renderer" => "renderer_resumed",
            part if part == b"[GalMediaCodec]flush()" => "codec_flush",
            part if part == b"[GalMediaCodec]stop()" => "codec_stop",
            part if part == b"[AudioPlayer]OnStart streamType=3" => "media_start",
            part if part == b"[PcmPlayThread]run - start StreamType=3,mShouldQuit=0" => "media_thread_start",
            part if part == b"[PcmPlayThread]run - stop , StreamType=3" => "media_thread_stop",
            part if part == b"[AudioPlayer]OnStop streamType=3" => "media_stop",
            part if part == b"[AudioPlayer]OnStart streamType=14" => "nav_audio_start",
            part if part == b"[PcmPlayThread]run - start StreamType=14,mShouldQuit=0" => "nav_thread_start",
            part if part == b"[PcmPlayThread]run - stop , StreamType=14" => "nav_thread_stop",
            part if part == b"[AudioPlayer]OnStop streamType=14" => "nav_audio_stop",
            part if part == b"[AudioPlayer]~AudioPlayer mAudioTrack "
                || part == b"[AudioPlayer]~AudioPlayer mAudioTrack" => "aa_player_destroy",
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
                part if part == b"decoder" => "video_decoder",
                part if part == b"surface" => "video_surface",
                part if part == b"config" => "video_config",
                b"play" => "video_play",
                b"stop" => "video_stop",
                part if part == b"shutdown" => "video_shutdown",
                part if part == b"focus1" => "video_focus1",
                part if part == b"focus2" => "video_focus2",
                _ => return None,
            },
        },
        part if part == b"AAProjection" => match msg {
            _ if aa_ping(msg) => "aa_ping_timeout",
            s if s.strip_prefix(b"GalConnectionSession : playbackStopCallback: ")
                .is_some_and(|n| unsigned(n, i64::from(i32::MAX))) => "aa_audio_stop_callback",
            part if part == b"GalReceiverService : ==> pingTimeOut, session=Wireless" => "aa_ping_wireless",
            part if part == b"GalReceiverService : ==> pingTimeOut, session=USB" => "aa_ping_usb",
            part if part == b"GalReceiver : stop" => "aa_receiver_stop",
            s if s.starts_with(b"GalReceiverService : ==> onDisconnected retry=") => {
                let body = std::str::from_utf8(s).ok()?.strip_suffix(" session=Wireless")?;
                let (retry, errno) = body.rsplit_once(" errno=")?;
                if !unsigned(errno.strip_prefix('-').unwrap_or(errno).as_bytes(), i64::from(i32::MAX)) {
                    return None;
                }
                match retry.strip_prefix("GalReceiverService : ==> onDisconnected retry=")? {
                    "true" => "aa_disconnect_retry",
                    "false" => "aa_disconnect_no_retry",
                    _ => return None,
                }
            }
            part if part == b"AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = RELEASE(4)" => "aa_focus_release",
            part if part == b"AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = GAIN(1)"
                || part == b"AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = GAIN_TRANSIENT(2)"
                || part == b"AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = GAIN_TRANSIENT_MAY_DUCK(3)" => "aa_focus_gain",
            part if part == b"d : isModemCalling = true" || part == b"d : isModemCalling = false" => "aa_modem_checked",
            part if part == b"d : isCalling = true" || part == b"d : isCalling = false" => "aa_call_checked",
            s if s.strip_prefix(b"AudioFocusManager : ==> setPhoneFocusState (HU->MD), focusState = ")
                .and_then(|s| s.strip_suffix(b", unsolicited = false"))
                .is_some_and(|s| crate::is_one_of(s, &[
                    b"GAIN(1)",
                    b"GAIN_TRANSIENT(2)",
                    b"LOSS(3)",
                    b"LOSS_TRANSIENT_CAN_DUCK(4)",
                    b"LOSS_TRANSIENT(5)",
                    b"GAIN_MEDIA_ONLY(6)",
                    b"GAIN_TRANSIENT_GUIDANCE_ONLY(7)",
                ])) => "aa_focus_reply",
            part if part == b"GalConnectionSession : guidanceStreamCallback = true" => "guidance_start",
            part if part == b"GalConnectionSession : guidanceStreamCallback = false" => "guidance_stop",
            part if part == b"AudioFocusManager : ==> startAudio, AANAVI(18)" => "nav_focus_start",
            part if part == b"AudioFocusManager : ==> endAudio, AANAVI(18)" => "nav_focus_stop",
            part if part == b"AudioFocusManager : canPhonePlay = true" => "phone_play_allowed",
            part if part == b"AudioFocusManager : canPhonePlay = false" => "phone_play_blocked",
            part if part == b"GalConnectionSession : Wireless << setGpmStatus: 6" => "aa_connected",
            part if part == b"WifiTransport : onDisconnectedCallback call onDisconnected" => "wifi_down",
            part if part == b"WifiTransport : onConnectedCallback call onConnected" => "wifi_up",
            _ => return None,
        },
        part if part == b"CarPlayService" => match msg {
            part if part == b"[ CarPlayService ] onSessionStarted() : transportType(1)" => "cp_session_wireless",
            part if part == b"[ CarPlayService ] onSessionFinalized() : transportType(1)" => "cp_session_wireless_end",
            part if part == b"[ CarPlayService ] onSessionStarted() : transportType(0)" => "cp_session_wired",
            part if part == b"[ CarPlayService ] onSessionFinalized() : transportType(0)" => "cp_session_wired_end",
            part if part == b"[ CarPlayService ] onScreenStarted()" => "cp_screen_start",
            part if part == b"[ CarPlayService ] onScreenStopped()" => "cp_screen_stop",
            part if part == b"[ CarPlayService ] onScreenTimeout()" => "cp_screen_timeout",
            s if s.starts_with(b"[ CarPlayService ] onAudioStreamStart() : streamType(") => {
                "cp_audio_start"
            }
            s if s.starts_with(b"[ CarPlayService ] onAudioStreamStop() : streamType(") => {
                "cp_audio_stop"
            }
            _ => cp_display(msg.strip_prefix(b"[ CarPlayService ] ")?)?.2,
        },
        part if part == b"TccCarPlay" && cp_retry(msg) => "cp_pcm_retry",
        part if part == b"DanpungClimate" => {
            if crate::is_one_of(msg, &[
                b"cpvehicle v=1 ev=4 lane=0 kind=4 flags=0",
                b"cpvehicle v=1 ev=4 lane=1 kind=4 flags=0",
            ]) {
                "cp_demo_requested"
            } else if msg == b"cpvehicle v=1 ev=8 lane=0 kind=6 flags=0" {
                "cp_demo_open"
            } else if msg == b"cpvehicle v=1 ev=8 lane=0 kind=5 flags=0" {
                "cp_demo_drawn"
            } else if msg.strip_prefix(b"cpvehicle v=1 ev=8 lane=0 kind=7 flags=")
                .is_some_and(|s| matches!(s, [b'0'..=b'7'])) {
                "cp_demo_close"
            } else if msg.starts_with(b"climbridge v=1 side=dcore stage=hello rc=0 n=") {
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
    max_ms: Option<u32>,
}

// Keys can only come from the two static dictionaries (signal, Cause).
// An input flood cannot grow this vector with a new string on every line.
#[derive(Default)]
pub(super) struct Samples(Vec<Count>);

impl Samples {
    pub(super) fn add(&mut self, (label, ms): Sample, offset: u32) {
        if let Some(row) = self.0.iter_mut().find(|r| r.label == label) {
            row.n = row.n.saturating_add(1);
            row.gap = row.gap.max(offset.abs_diff(row.last));
            row.last = offset;
            row.max_ms = row.max_ms.max(ms);
        } else {
            self.0.push(Count {
                label,
                n: 1,
                first: offset,
                last: offset,
                gap: 0,
                max_ms: ms,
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
            // Duration measured by the reporting thread, separate from the
            // four timestamps/counts derived from the logger observations.
            if let Some(ms) = row.max_ms {
                let _ = writeln!(text, "{phase}_{}_max_ms={ms}", row.label);
            }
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

    pub(super) fn observe(&self, now: u32, signal: Option<Sample>, cause: Option<Cause>) {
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
                .filter(|&name| Some(name) != signal.map(|s| s.0))
            {
                samples.add((name, None), offset);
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
    fn display_tokens_do_not_enter_the_summary() {
        assert_eq!(cp_display(b"onNotifyDecodeFailure() : type(2)"), Some((17, 2, "cp_decode_2")));
        assert_eq!(cp_display(b"onNotifyDecodeFailure() : type(3)"), Some((17, 3, "cp_decode_3")));
        assert!(cp_display(b"onNotifyDecodeFailure() : type(3) note").is_none());
        assert!(cp_display(b"showDisplay() : Surface(name=null)/@0x").is_none());
        assert!(cp_display(b"showDisplay() : Surface(name=null)/@0xfeed12345").is_none());
        assert!(cp_display(b"showDisplay() : Surface(name=null)/@0x1234-T").is_none());
        assert!(sample(b"CarPlay_", b"[ CarPlayService ] hideDisplay()").is_none());
        assert_eq!(sample(b"CarPlayService", b"[ CarPlayService ] hideDisplay()"),Some(("cp_hide",None)));
    }

    #[test]
    fn nav_reader_stop_and_media_signals_never_include_input_text() {
        let callback = b"GalConnectionSession : playbackStopCallback: ";
        for suffix in ["", " -1", "+1", "1 x", "1.0", "2147483648"] {
            assert_eq!(signal(b"AAProjection", &[&callback[..], suffix.as_bytes()].concat()), None);
        }
        assert_eq!(sample(b"AAProjection", b"GalConnectionSession : playbackStopCallback: 1"), Some(("aa_audio_stop_callback", None)));
        let data = "src=aa aaav v=2 link=2 high=1 ch=4 sync=0 limit=300 vtc=1 min=9 max=17 on=0 gate=1 start=1 opt=0 bad=0 audio=0 video=0 pair=0 paced=0 miss=0 skew=0 lag=0 wait=0 focus=1 hints=1 clock=1 elapsed=0 done=0 abort=0 samples=0 pre=0 post=0 late=0 bound=0";
        let get = |s: &str| signal(b"DanpungLane", s.as_bytes());
        assert_eq!(get(data), Some("aa_sync_idle"));
        let request = format!("12:00:01 t=42 {}", data.replace("sync=0", "sync=1"));
        assert_eq!(get(&request), Some("aa_sync_requested"));
        assert_eq!(get(&request.replace("on=0", "on=1")), Some("aa_sync_on"));
        for invalid in [
            data.replace("src=aa", "src=cp"),
            data.replace("sync=0", "sync=2"),
            data.replace("on=0", "on=1"),
            data.replace("done=0", "done=1 private"),
        ] {
            assert_eq!(get(&invalid), None);
        }
        assert_eq!(signal(b"dalvikvm", b"Verifier rejected class Lcom/daudio/app/dipo/telechips/CarPlayService;"), Some("cp_service_rejected"));
        assert_eq!(signal(b"dalvikvm", b"Verifier rejected class Lcom/daudio/app/dipo/telechips/CarPlayService; private"), None);
    }

    #[test]
    fn followup_stops_at_deadline_without_wrapping_or_untrusted_output() {
        let start = u32::MAX - 4;
        let f = Follow::new(start);
        f.observe(start.wrapping_sub(1), Some(("stale", None)), None);
        f.observe(start, Some(("video_play", None)), Some(Cause::AaVideo("play")));
        f.observe(start.wrapping_add(20), Some(("video_play", None)), None);
        f.observe(start.wrapping_add(14_999), Some(("video_play", None)), None);
        f.observe(start.wrapping_add(15_000), Some(("late", None)), None);
        f.observe(
            start.wrapping_add(530),
            Some(("cp_screen_timeout", None)),
            Some(Cause::CpTimeout),
        );
        let s = f.finish().unwrap();
        assert!(s.contains("post.video_play=3,0,14999,14979\n"));
        assert!(s.contains("post.aa_video_restarts=1,0,0,0\n"));
        assert!(s.contains("post.cp_screen_timeout=1,530,530,0\n"));
        assert!(!s.contains("stale") && !s.contains("post.late"));
        assert!(f.finish().is_none());
    }

    // WifiMonitor repeats hostapd's disconnect event.
    #[test]
    fn wifi_clients_are_counted_once_and_without_an_address() {
        let sta = "13:24:59:A4:B3:C2";
        for (tag, msg, label) in [
            ("hostapd", format!("nl80211: Delete station {sta}"), None),
            ("hostapd", "wlan0: Event DISASSOC (1) received".into(), None),
            ("hostapd", format!("wlan0: STA {sta} IEEE 802.11: disassociated"), Some("wifi_disassociated")),
            ("hostapd", format!("wlan0: AP-STA-DISCONNECTED {sta} peer=LEGACY\n"), Some("wifi_peer_down")),
            ("WifiMonitor", format!("handleHostApEvents AP-STA-DISCONNECTED {sta} peer=LEGACY"), None),
            ("hostapd", format!("wlan1: AP-STA-CONNECTED {sta} peer=LEGACY\r\n"), Some("wifi_peer_up")),
            ("hostapd", "wlan0: AP-DISABLED ".into(), Some("wifi_ap_down")),
            ("hostapd", "wlan0: Deauthenticate all stations".into(), Some("wifi_deauth_all")),
            ("hostapd", format!("wlan0: STA {sta} IEEE 802.11: disassociated due to inactivity"), Some("wifi_inactive")),
            ("hostapd", format!("wlan0: STA {sta} IEEE 802.11: disconnected due to excessive missing ACKs"),
                Some("wifi_missing_acks")),
        ] {
            let (tag, msg) = (tag.as_bytes(), msg.as_bytes());
            assert_eq!(sample(tag, msg), label.map(|l| (l, None)), "{}", String::from_utf8_lossy(msg));
            // The ordinary recorder's AA timing must not change with this.
            assert_eq!(signal(tag, msg), None);
        }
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
            d.observe(b"DanpungPCM", 4, 12, b"xrun v=1 active=1", 124),
            Some(Cause::PcmXrun(crate::supervisor::Xrun::Unknown))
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
