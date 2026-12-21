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
        if let Some(start) = self.start.take() {
            let dt = now.saturating_sub(start);
            // A clock step, midnight, or an orphaned start is not a sample.
            if (0..=10_000).contains(&dt) {
                self.count = self.count.saturating_add(1);
                self.max_ms = self.max_ms.max(dt);
            }
        }
    }
    fn write(&self, output: &mut B, samples: &str, peak: &str) {
        if self.count > 0 {
            kvn(output, samples, self.count);
            kvn(output, peak, self.max_ms);
        }
    }
}

#[derive(Default)]
pub(super) struct Monitor {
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
}

impl Monitor {
    fn reset_pending(&mut self) {
        self.cadence.start = None;
        self.media.start = None;
        self.nav_start.start = None;
        self.nav_stop.start = None;
        self.reset_video();
        self.tcp.start = None;
    }

    fn reset_video(&mut self) {
        self.config_play.start = None;
        self.play_config.start = None;
        self.surface_play.start = None;
    }

    pub(super) fn observe(&mut self, line: &Ln) {
        if !matches!(line.tag.as_slice(), b"GalReceiver" | b"AAProjection") {
            return;
        }
        let Some(mark) = crate::incident::signal(&line.tag, &line.msg) else {
            return;
        };
        let pid = num(&line.pid);
        if pid <= 0 {
            return;
        }
        if self.pid != pid {
            self.reset_pending();
            self.pid = pid;
        }
        let now = millis(&line.stamp);
        match mark {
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
            "tcp_accept" => self.tcp.start = Some(now),
            "aa_connected" => self.tcp.end(now),
            "wifi_down" => self.reset_pending(),
            _ => {}
        }
    }

    pub(super) fn append(&self, out: &mut B) {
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
    }
}

#[cfg(test)]
mod tests {
    use crate::logd::{BasicFilter, Filter, Start};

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
