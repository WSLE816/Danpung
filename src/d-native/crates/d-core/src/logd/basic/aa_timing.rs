// SPDX-License-Identifier: GPL-3.0-or-later
//! Segment counters before event deduplication. These are time differences
//! between OEM log statements; they never imply audio or video presentation.
use super::{kvn, millis, num, Ln, B};

#[derive(Default)]
struct Pair {
    start: Option<i32>,
    count: i32,
    max_ms: i32,
}

impl Pair {
    fn end(&mut self, now: i32) {
        self.finish(now);
    }

    fn finish(&mut self, now: i32) -> Option<i32> {
        if let Some(start) = self.start.take() {
            let dt = now.saturating_sub(start);
            // A clock step, midnight, or an orphaned start is not a sample.
            if (0..=10_000).contains(&dt) {
                self.count = self.count.saturating_add(1);
                self.max_ms = self.max_ms.max(dt);
                return Some(dt);
            }
        }
        None
    }

    fn write(&self, output: &mut B, samples: &str, peak: &str) {
        if self.count > 0 {
            kvn(output, samples, self.count);
            kvn(output, peak, self.max_ms);
        }
    }
}

#[derive(Default)]
struct ReaderStop {
    worker: i32,
    reader: i32,
    pcm_end: Option<i32>,
    callback: Pair,
    slow: i32,
    split: i32,
    to_pcm: i32,
    from_pcm: i32,
}

impl ReaderStop {
    fn cancel(&mut self) {
        self.worker = 0;
        self.reader = 0;
        self.pcm_end = None;
        self.callback.start = None;
    }

    // The guide focus message is emitted by a worker. Only the matching
    // GalReader return bounds the read-side pause. Report its PCM split
    // only when the same guide worker was seen both starting and stopping.
    fn observe(&mut self, mark: &str, tid: i32, now: i32) {
        match mark {
            "nav_audio_start" | "media_start" | "media_stop" | "tcp_accept"
            | "aa_connected" | "aa_receiver_stop" | "aa_ping_timeout"
            | "aa_disconnect_retry" | "aa_disconnect_no_retry" => self.cancel(),
            "nav_thread_start" => {
                self.cancel();
                self.worker = tid;
            }
            "nav_audio_stop" => {
                self.reader = tid;
                self.pcm_end = None;
                self.callback.start = Some(now);
            }
            "nav_thread_stop" if tid > 0 && tid == self.worker => {
                self.worker = 0;
                self.pcm_end = Some(now);
            }
            "aa_audio_stop_callback" if tid > 0 && tid == self.reader => {
                if let Some(start) = self.callback.start {
                    if let Some(elapsed) = self.callback.finish(now) {
                        if elapsed >= 2_000 {
                            self.slow = self.slow.saturating_add(1);
                        }
                        if let Some(end) = self.pcm_end.filter(|&end| (start..=now).contains(&end)) {
                            self.split = self.split.saturating_add(1);
                            self.to_pcm = self.to_pcm.max(end.saturating_sub(start));
                            self.from_pcm = self.from_pcm.max(now.saturating_sub(end));
                        }
                    }
                }
                self.cancel();
            }
            _ => {}
        }
    }

    fn fields(&self, mut emit: impl FnMut(&str, i32)) {
        if self.callback.count > 0 {
            emit("aa_nav_stop_callback_pairs", self.callback.count);
            emit("aa_nav_stop_callback_max_ms", self.callback.max_ms);
            emit("aa_nav_stop_callback_ge2s", self.slow);
        }
        if self.split > 0 {
            emit("aa_nav_stop_pcm_pairs", self.split);
            emit("aa_nav_stop_pcm_max_ms", self.to_pcm);
            emit("aa_nav_pcm_callback_max_ms", self.from_pcm);
        }
    }
}

#[derive(Default)]
pub(super) struct Monitor {
    stop: ReaderStop,
    shutdown: crate::incident::AaShutdown,
    shutdown_pings: i32,
    pid: i32,
    dispatch: i32,
    cadence: Pair,
    media: Pair,
    nav_start: Pair,
    nav_stop: Pair,
    config_play: Pair,
    play_config: Pair,
    surface_play: Pair,
    tcp: Pair,
    focus_tid: i32,
    first_modem: Pair,
    first_call: Pair,
    focus_gain: Pair,
    focus_release: Pair,
}

impl Monitor {
    fn reset_focus(&mut self) {
        self.focus_tid = 0;
        self.first_modem.start = None;
        self.first_call.start = None;
        self.focus_gain.start = None;
        self.focus_release.start = None;
    }

    fn reset_pending(&mut self) {
        self.stop.cancel();
        self.cadence.start = None;
        self.media.start = None;
        self.nav_start.start = None;
        self.nav_stop.start = None;
        self.reset_video();
        self.tcp.start = None;
        self.reset_focus();
    }

    fn reset_video(&mut self) {
        self.config_play.start = None;
        self.play_config.start = None;
        self.surface_play.start = None;
    }

    pub(super) fn observe(&mut self, line: &Ln) {
        if !crate::is_one_of(line.tag, &[b"GalReceiver", b"AAProjection"]) {
            return;
        }
        if self.shutdown.observe(line.tag, num(line.pid), line.msg, millis(line.stamp) as u32) {
            self.shutdown_pings = self.shutdown_pings.saturating_add(1);
        }
        // Even an unrecognized request supersedes an older one. A malformed
        // request must not donate the next reply to its predecessor.
        if line.tag == b"AAProjection"
            && line.msg.starts_with(b"AudioFocusManager : ==> onAudioFocusRequest ")
        {
            self.reset_focus();
        }
        let Some(mark) = crate::incident::signal(line.tag, line.msg) else {
            // An unrecognized audio stream or malformed completion must
            // never donate another reader event to a pending guide stop.
            if (line.tag == b"GalReceiver"
                && (line.msg.starts_with(b"[AudioPlayer]OnStart")
                    || line.msg.starts_with(b"[AudioPlayer]OnStop")))
                || (line.tag == b"AAProjection"
                    && line.msg.starts_with(b"GalConnectionSession : playbackStopCallback:")
                    && num(line.tid) == self.stop.reader)
            {
                self.stop.cancel();
            }
            return;
        };
        let pid = num(line.pid);
        if pid <= 0 {
            return;
        }
        if self.pid != pid {
            self.reset_pending();
            self.pid = pid;
        }
        let now = millis(line.stamp);
        self.stop.observe(mark, num(line.tid), now);
        match mark {
            // Request and solicited reply are on the GalReader. A timeout
            // and disconnect on another thread may precede the late reply.
            "aa_focus_gain" | "aa_focus_release" => {
                self.focus_tid = num(line.tid);
                self.first_modem.start = Some(now);
                self.first_call.start = Some(now);
                if mark == "aa_focus_release" {
                    self.focus_release.start = Some(now);
                } else {
                    self.focus_gain.start = Some(now);
                }
            }
            "aa_modem_checked" | "aa_call_checked" | "aa_focus_reply"
                if self.focus_tid > 0 && self.focus_tid == num(line.tid) =>
            {
                match mark {
                    "aa_modem_checked" => self.first_modem.end(now),
                    "aa_call_checked" => {
                        // The modem check can be short-circuited. Never
                        // attribute a later high-priority query to it.
                        self.first_modem.start = None;
                        self.first_call.end(now);
                    }
                    _ => {
                        // Both request paths must pass the first call check.
                        // Omit incomplete traces, including dropped OEM rows.
                        if self.first_call.start.is_none() {
                            self.focus_gain.end(now);
                            self.focus_release.end(now);
                        }
                        self.reset_focus();
                    }
                }
            }
            "dispatch32789" if line.level == b"E" => {
                self.dispatch = self.dispatch.saturating_add(1);
                self.cadence.end(now);
                self.cadence.start = Some(now);
            }
            "media_start" => self.media.start = Some(now),
            "media_thread_start" => self.media.end(now),
            "media_stop" => self.media.start = None,
            "nav_audio_start" => {
                self.nav_start.start = Some(now);
                self.nav_stop.start = None;
            }
            "nav_thread_start" => self.nav_start.end(now),
            "nav_audio_stop" => {
                self.nav_start.start = None;
                self.nav_stop.start = Some(now);
            }
            "nav_focus_stop" => self.nav_stop.end(now),
            "video_surface" => {
                self.reset_video();
                self.surface_play.start = Some(now);
            }
            "video_config" if self.play_config.start.is_some() => self.play_config.end(now),
            "video_config" => self.config_play.start = Some(now),
            "video_play" => {
                self.surface_play.end(now);
                if self.config_play.start.is_some() {
                    self.config_play.end(now);
                } else {
                    self.play_config.start = Some(now);
                }
            }
            "video_stop" | "video_shutdown" => self.reset_video(),
            "tcp_accept" => {
                self.reset_focus();
                self.tcp.start = Some(now);
            }
            "aa_connected" => {
                self.reset_focus();
                self.tcp.end(now);
            }
            "wifi_up" | "wifi_down" => self.reset_pending(),
            _ => {}
        }
    }

    pub(super) fn append_pre_stop(&self, out: &mut String) {
        use std::fmt::Write;
        self.stop.fields(|key, value| {
            let _ = writeln!(out, "pre_{key}={value}");
        });
    }

    pub(super) fn append(&self, out: &mut B) {
        self.stop.fields(|key, value| kvn(out, key, value));
        if self.shutdown_pings > 0 {
            kvn(out, "aa_ping_after_poweroff", self.shutdown_pings);
        }
        if self.dispatch > 0 {
            kvn(out, "aa_dispatch32789", self.dispatch);
            self.cadence
                .write(out, "aa_dispatch_intervals", "aa_dispatch_max_gap_ms");
        }
        self.media
            .write(out, "aa_music_pcm_pairs", "aa_music_pcm_max_ms");
        self.nav_start
            .write(out, "aa_nav_pcm_pairs", "aa_nav_pcm_max_ms");
        self.nav_stop.write(
            out,
            "aa_nav_focus_release_pairs",
            "aa_nav_focus_release_max_ms",
        );
        self.config_play.write(
            out,
            "aa_video_config_play_pairs",
            "aa_video_config_play_max_ms",
        );
        self.play_config.write(
            out,
            "aa_video_play_config_pairs",
            "aa_video_play_config_max_ms",
        );
        self.surface_play.write(
            out,
            "aa_video_surface_play_pairs",
            "aa_video_surface_play_max_ms",
        );
        self.tcp
            .write(out, "aa_accept_active_pairs", "aa_accept_active_max_ms");
        self.first_modem.write(out, "aa_focus_to_modem_pairs", "aa_focus_to_modem_max_ms");
        self.first_call.write(out, "aa_focus_to_call_pairs", "aa_focus_to_call_max_ms");
        self.focus_gain.write(out, "aa_focus_gain_pairs", "aa_focus_gain_max_ms");
        self.focus_release.write(out, "aa_focus_release_pairs", "aa_focus_release_max_ms");
    }
}

#[cfg(test)]
mod tests {
    use crate::logd::{BasicFilter, Filter, Start};

    #[test]
    fn nav_reader_stop_counts_completed_reader_pairs_only() {
        let mut m = super::Monitor::default();
        let nav = "[AudioPlayer]OnStop streamType=14";
        let pcm = "[PcmPlayThread]run - stop , StreamType=14";
        let cb = "GalConnectionSession : playbackStopCallback: 2";
        let mut see = |time: &str, pid: &str, tid: &str, msg: &str| {
            m.observe(&super::Ln {
                stamp: format!("12-31 08:37:{time}").as_bytes(),
                pid: pid.as_bytes(),
                tid: tid.as_bytes(),
                tag: if msg.starts_with('[') { b"GalReceiver" } else { b"AAProjection" },
                msg: msg.as_bytes(),
                ..Default::default()
            });
        };
        let (p, reader) = ("37", "86");
        see("28.160", p, reader, "[AudioPlayer]OnStart streamType=14");
        see("28.180", p, "55", "[PcmPlayThread]run - start StreamType=14,mShouldQuit=0");
        see("29.110", p, reader, nav);
        see("29.300", p, "51", pcm); // another worker
        see("29.400", p, "57", cb); // a different reader
        see("30.000", p, "58", "GalConnectionSession : playbackStopCallback: 2 private");
        see("31.370", p, "55", pcm);
        see("31.520", p, "55", "AudioFocusManager : ==> endAudio, AANAVI(18)");
        see("31.520", p, reader, cb);
        see("31.800", p, reader, cb); // duplicate
        see("32.000", p, reader, nav);
        see("32.430", p, reader, cb); // no worker observations
        for boundary in [
            "[AudioPlayer]OnStart streamType=14",
            "[AudioPlayer]OnStop streamType=3",
            "[AudioPlayer]OnStop streamType=5",
            "GalConnectionSession : playbackStopCallback: 2 private",
            "GalReceiverService : ==> onDisconnected retry=true errno=0 session=Wireless",
            "WifiTransport : onDisconnectedCallback call onDisconnected",
            "GalReceiver : AA ping timed out!! [3000]ms has been passed.",
            "GalReceiver : stop",
            "GalConnectionSession : Wireless << setGpmStatus: 6",
        ] {
            see("33.000", p, reader, nav);
            see("33.150", p, reader, boundary);
            see("35.990", p, reader, cb);
        }
        see("36.000", p, reader, nav);
        see("37.000", "38", reader, cb);
        see("38.000", p, reader, nav);
        see("37.000", p, reader, cb);
        see("39.000", p, reader, nav);
        see("49.001", p, reader, cb);
        see("50.000", p, "0", nav);
        see("52.000", p, "0", cb);
        see("53.000", p, reader, nav);
        see("55.000", p, reader, cb);
        let mut v = Vec::new();
        m.append(&mut v);
        let stats = String::from_utf8(v).unwrap();
        for item in [
            "aa_nav_stop_callback_pairs=3",
            "aa_nav_stop_callback_max_ms=2410",
            "aa_nav_stop_callback_ge2s=2",
            "aa_nav_stop_pcm_pairs=1",
            "aa_nav_stop_pcm_max_ms=2260",
            "aa_nav_pcm_callback_max_ms=150",
        ] {
            assert!(stats.lines().any(|s| s == item), "{item}: {stats}");
        }
    }

    #[test]
    fn distinguish_standby_ping_in_segment_counters() {
        let mut monitor = super::Monitor::default();
        let mut stats = Vec::new();
        for (sec, tag, msg) in [
            (0, "AAProjection", "GalReceiverService : onPowerStatusChanged: 2"),
            (1, "AAProjection", "GalReceiverService : mScreenReceiver = ACTION_SCREEN_OFF"),
            (2, "GalReceiver", "[AudioSink]playbackStop"),
            (4, "AAProjection", "GalReceiverService : onPowerStatusChanged: 6"),
            (5, "GalReceiver", "[VideoSink]playbackStop()"),
            (20, "AAProjection", "GalReceiver : AA ping timed out!! [3000]ms has been passed."),
            (23, "GalReceiver", "[VideoSink]playbackStart()"),
            (24, "AAProjection", "GalReceiver : AA ping timed out!! [3000]ms has been passed."),
        ] {
            monitor.observe(&super::Ln {
                stamp: format!("12-22 16:00:{sec:02}.000").as_bytes(),
                pid: b"11", tid: b"11", tag: tag.as_bytes(), msg: msg.as_bytes(),
                ..Default::default()
            });
        }
        monitor.append(&mut stats);
        assert!(stats.split(|b| *b == b'\n').any(|row| row == b"aa_ping_after_poweroff=1"));
    }

    #[test]
    fn late_release_reply_after_ping_is_paired_only_on_its_reader() {
        let mut monitor = super::Monitor::default();
        let request = "AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = RELEASE(4)";
        let reply = "AudioFocusManager : ==> setPhoneFocusState (HU->MD), focusState = LOSS(3), unsolicited = false";
        let modem = "d : isModemCalling = false";
        let calling = "d : isCalling = false";
        for (time, tid, msg) in [
            ("15.230", "12", request),
            ("16.230", "13", modem),
            ("17.230", "13", reply),
            ("18.680", "11", "GalReceiver : AA ping timed out!! [3000]ms has been passed."),
            ("19.350", "11", "GalReceiverService : ==> onDisconnected retry=true errno=0 session=Wireless"),
            ("19.360", "12", modem),
            ("19.360", "12", calling),
            ("19.380", "12", modem),
            ("19.390", "12", reply),
            ("20.000", "12", request),
            ("20.010", "12", "d : isCalling = true"),
            ("20.020", "12", modem),
            ("20.030", "11", "GalConnectionSession : Wireless << setGpmStatus: 6"),
            ("20.040", "12", reply),
            ("21.000", "12", request),
            ("21.010", "12", reply),
            ("21.020", "12", request),
            ("21.030", "12", "AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = RELEASE(3)"),
            ("21.040", "12", calling),
            ("21.050", "12", reply),
        ] {
            monitor.observe(&super::Ln {
                stamp: format!("12-19 17:22:{time}").as_bytes(),
                pid: b"11", tid: tid.as_bytes(), tag: b"AAProjection", msg: msg.as_bytes(),
                ..Default::default()
            });
        }
        assert_eq!((monitor.first_modem.count, monitor.first_modem.max_ms), (1, 4130));
        assert_eq!((monitor.first_call.count, monitor.first_call.max_ms), (2, 4130));
        assert_eq!((monitor.focus_release.count, monitor.focus_release.max_ms), (1, 4160));
    }

    #[test]
    fn only_matching_streams_same_pid_and_monotonic_pairs_are_reported() {
        let dir = std::env::temp_dir().join(format!("dcore-aa-timing-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
        for (time, pid, line) in [
            (
                "15.040",
                842,
                "I GalReceiver: [AudioPlayer]OnStart streamType=14",
            ),
            (
                "15.050",
                842,
                "I GalReceiver: [PcmPlayThread]run - start StreamType=14,mShouldQuit=0",
            ),
            (
                "19.520",
                842,
                "I GalReceiver: [AudioPlayer]OnStop streamType=14",
            ),
            (
                "19.940",
                842,
                "D AAProjection: AudioFocusManager : ==> endAudio, AANAVI(18)",
            ),
            (
                "20.000",
                842,
                "E GalReceiver: Failed to dispatch message of type 32789 size=4",
            ),
            (
                "21.010",
                842,
                "E GalReceiver: Failed to dispatch message of type 32789 size=4",
            ),
            (
                "21.100",
                842,
                "E GalReceiver: Failed to dispatch message of type 32789 size=4 private",
            ),
            (
                "21.120",
                842,
                "I GalReceiver: [VideoSink]handleCodecConfig()",
            ),
            ("21.600", 842, "I GalReceiver: [VideoSink]playbackStart()"),
            ("21.810", 842, "I GalReceiver: [VideoSink]setSurface()"),
            ("21.820", 842, "I GalReceiver: [VideoSink]playbackStart()"),
            (
                "22.040",
                842,
                "I GalReceiver: [VideoSink]handleCodecConfig()",
            ),
            (
                "22.400",
                842,
                "I GalReceiver: [AudioPlayer]OnStart streamType=3",
            ),
            (
                "22.600",
                843,
                "I GalReceiver: [PcmPlayThread]run - start StreamType=3,mShouldQuit=0",
            ),
            (
                "24.200",
                843,
                "I GalReceiver: [AudioPlayer]OnStart streamType=3",
            ),
            (
                "23.100",
                843,
                "I GalReceiver: [PcmPlayThread]run - start StreamType=3,mShouldQuit=0",
            ),
            (
                "24.300",
                843,
                "I GalReceiver: runWirelessListenThread() - accepted ok:  71",
            ),
            (
                "25.200",
                843,
                "D AAProjection: GalConnectionSession : Wireless << setGpmStatus: 6",
            ),
        ] {
            basic
                .feed_line(format!("12-19 17:22:{time} {pid} 236 {line}").as_bytes())
                .unwrap();
        }
        assert_eq!(basic.finish(None), 0);
        let stats = std::fs::read_to_string(dir.join("filter.stats")).unwrap();
        for mark in [
            "aa_nav_pcm_max_ms=10",
            "aa_nav_focus_release_max_ms=420",
            "aa_dispatch32789=2",
            "aa_dispatch_max_gap_ms=1010",
            "aa_video_config_play_max_ms=480",
            "aa_video_play_config_max_ms=220",
            "aa_video_surface_play_max_ms=10",
            "aa_accept_active_max_ms=900",
        ] {
            assert!(stats.lines().any(|s| s == mark), "{mark}");
        }
        assert!(!stats.contains("aa_music_pcm"));
        assert!(!stats.contains("private"));
        std::fs::remove_dir_all(dir).unwrap();
    }
}
