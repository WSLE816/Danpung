// SPDX-License-Identifier: GPL-3.0-or-later
//! Retrospective mode for the same event, navigation, detail and session
//! filters as a normal recording. No live queries, app broadcasts, profile
//! updates, segment rotation or filesystem writes during replay.
use super::{BasicFilter, DetailFilter, FeedStatus, Filter, Route};
use std::io;

#[derive(Default)]
pub(super) struct Lines<const CAP: usize> {
    bytes: Vec<u8>,
    dropped: u32,
}

impl<const CAP: usize> Lines<CAP> {
    pub fn append(&mut self, line: &[u8]) {
        // Make space in whole rows, in batches. Retain the latest evidence
        // (including the trigger) under a flood without quadratic shifts.
        if line.len() >= CAP {
            self.dropped = self.dropped.saturating_add(1);
            return;
        }
        let need = line.len() + 1;
        if self.bytes.len().saturating_add(need) > CAP {
            let mut cut = 0;
            let goal = need.max(CAP / 8);
            for row in self.bytes.split_inclusive(|&b| b == b'\n') {
                cut += row.len();
                self.dropped = self.dropped.saturating_add(1);
                if cut >= goal {
                    break;
                }
            }
            self.bytes.drain(..cut);
        }
        if self.bytes.try_reserve(need).is_err() {
            self.dropped = self.dropped.saturating_add(1);
            return;
        }
        self.bytes.extend_from_slice(line);
        self.bytes.push(b'\n');
    }
}

#[derive(Default)]
pub(super) struct Primary {
    pub events: Lines<{ 512 * 1024 }>,
    pub nav: Lines<{ 1024 * 1024 }>,
}

#[derive(Default)]
pub(super) struct More {
    pub detail: Lines<{ 2 * 1024 * 1024 }>,
    pub sessions: Lines<{ 256 * 1024 }>,
    pub rate_dropped: i32,
}

pub(crate) struct Replay {
    basic: BasicFilter,
    detail: DetailFilter,
}

pub(crate) struct Rows {
    pub events: Vec<u8>,
    pub nav: Vec<u8>,
    pub detail: Vec<u8>,
    pub sessions: Vec<u8>,
    pub dropped: u32,
    pub rate_dropped: i32,
}

impl Replay {
    pub(crate) fn new() -> Self {
        Self {
            basic: BasicFilter::retrospective(),
            detail: DetailFilter::retrospective(),
        }
    }

    pub(crate) fn feed(&mut self, route: Route, raw: &[u8]) -> io::Result<()> {
        let line = raw.strip_suffix(b"\n").unwrap_or(raw);
        if route.basic && self.basic.feed_line(line) != Ok(FeedStatus::Continue)
            || route.detail && self.detail.feed_line(line) != Ok(FeedStatus::Continue)
        {
            return Err(io::ErrorKind::InvalidData.into());
        }
        Ok(())
    }

    pub(crate) fn append_pre_stop(&self, text: &mut String) {
        self.basic.append_pre_stop(text);
    }

    pub(crate) fn finish(self) -> io::Result<Rows> {
        let primary = self.basic.into_rows().ok_or(io::ErrorKind::InvalidData)?;
        let more = self.detail.into_rows().ok_or(io::ErrorKind::InvalidData)?;
        Ok(Rows {
            dropped: [
                primary.events.dropped,
                primary.nav.dropped,
                more.detail.dropped,
                more.sessions.dropped,
            ]
            .into_iter()
            .fold(0, u32::saturating_add),
            rate_dropped: more.rate_dropped,
            events: primary.events.bytes,
            nav: primary.nav.bytes,
            detail: more.detail.bytes,
            sessions: more.sessions.bytes,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn nav_reader_stop_survives_an_incident_without_a_live_segment() {
        let mut replay = Replay::new();
        for (time, tid, row) in [
            ("28.160", 8, "I GalReceiver: [AudioPlayer]OnStart streamType=14"),
            ("28.170", 7, "I GalReceiver: [PcmPlayThread]run - start StreamType=14,mShouldQuit=0"),
            ("29.110", 8, "I GalReceiver: [AudioPlayer]OnStop streamType=14"),
            ("30.010", 6, "D AAProjection: GalConnectionSession : playbackStopCallback: 6"),
            ("31.370", 7, "I GalReceiver: [PcmPlayThread]run - stop , StreamType=14"),
            ("31.520", 8, "D AAProjection: GalConnectionSession : playbackStopCallback: 2"),
        ] {
            let text = format!("12-31 08:37:{time} 10 {tid} {row}");
            replay.feed(Route { basic: true, detail: true }, text.as_bytes()).unwrap();
        }
        let mut text = String::new();
        replay.append_pre_stop(&mut text);
        assert_eq!(text, concat!(
            "pre_aa_nav_stop_callback_pairs=1\npre_aa_nav_stop_callback_max_ms=2410\n",
            "pre_aa_nav_stop_callback_ge2s=1\npre_aa_nav_stop_pcm_pairs=1\n",
            "pre_aa_nav_stop_pcm_max_ms=2260\npre_aa_nav_pcm_callback_max_ms=150\n",
        ));
        replay.finish().unwrap();
    }

    #[test]
    fn ordinary_and_retrospective_filters_render_the_same_typed_rows() {
        use std::fs;
        let dir = std::env::temp_dir().join(format!("dcore-history-check-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let mut basic = BasicFilter::open(&dir, &Default::default()).unwrap();
        let mut detail = DetailFilter::open(&dir, &Default::default()).unwrap();
        let mut replay = Replay::new();
        for i in 0..64 {
            for input in [
                "I GalReceiver: [VideoSink]playbackStart()",
                "I GalReceiver: [VideoSink]setVideoFocus() focusMode=1",
                "I DanpungLane: 2026-12-18 19:00:00.210 t=100 up=77 src=aa aactl v=1 seq=1 ev=13 a=6 b=4 c=4731 d=101",
                "I CarPlayService: [ CarPlayService ] onSessionStarted() : transportType(1)",
                "I DanpungLane: 2026-12-18 19:00:00.210 t=100 up=77 src=aa aactl v=1 seq=2 ev=5 a=8 b=8 c=0 d=412",
                "I TccCarPlay: screen stream timeout - body",
                "I DanpungLane: 2026-12-18 19:00:00.210 t=100 up=77 src=aa aactl v=1 seq=3 ev=5 a=8 b=8 c=0 d=412",
            ] {
                let raw = format!("12-18 19:{:02}:{:02}.210 839 3019 {input}", i / 60, i % 60);
                let line = raw.as_bytes();
                replay
                    .feed(
                        Route {
                            basic: true,
                            detail: true,
                        },
                        line,
                    )
                    .unwrap();
                basic.feed_line(line).unwrap();
                detail.feed_line(line).unwrap();
            }
        }
        assert_eq!(basic.finish(None), 0);
        assert_eq!(detail.finish(None), 0);
        let rows = replay.finish().unwrap();
        assert_eq!(rows.dropped, 0);
        for (name, got) in [
            ("events", rows.events),
            ("navlog", rows.nav),
            ("sessions", rows.sessions),
            ("detail", rows.detail),
        ] {
            let normal = fs::read(dir.join(format!("{name}.txt"))).unwrap();
            assert!(!normal.is_empty(), "{name}");
            // The ordinary CP transport summary can also sample the live
            // uptime. The replay only has the two input timestamps.
            let common = |bytes: Vec<u8>| {
                String::from_utf8(bytes)
                    .unwrap()
                    .lines()
                    .map(|line| {
                        if !line.contains("cplink v=") {
                            return line.to_owned();
                        }
                        line.split(' ')
                            .map(|word| {
                                if let Some((field @ ("first" | "last"), n)) = word.split_once('=')
                                {
                                    assert!(n.parse::<i32>().is_ok());
                                    field
                                } else {
                                    word
                                }
                            })
                            .collect::<Vec<_>>()
                            .join(" ")
                    })
                    .collect::<Vec<_>>()
            };
            let a = common(normal);
            let b = common(got);
            for (i, (x, y)) in a.iter().zip(&b).enumerate() {
                assert_eq!(x, y, "{name}[{i}]");
            }
            assert_eq!(a.len(), b.len(), "{name}");
        }
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn invalid_compact_source_cannot_displace_the_real_screen_geometry() {
        let mut replay = Replay::new();
        let route = Route {
            basic: true,
            detail: true,
        };
        for (seq, tag) in [(1, "DanpungLa\x7fne"), (2, "DanpungLane")] {
            let row = format!(
                "12-01 09:32:05.023 300 301 I {tag}: 2026-12-01 09:00:00.000 t=1700000000000 up=123 \
                 src=aa aacompact v=1 seq={seq} vid=800x465 reg=800x465 surf=800x465 dpi=160"
            );
            replay.feed(route, row.as_bytes()).unwrap();
        }
        let rows = replay.finish().unwrap();
        let detail = std::str::from_utf8(&rows.detail).unwrap();
        assert_eq!(detail.lines().count(), 1);
        assert!(detail.contains("DanpungLane: aacompact v=1 seq=2 "));
        assert_eq!(rows.rate_dropped, 0);
    }

    #[test]
    fn valid_compact_geometry_never_releases_a_hex_identifier_as_its_tag() {
        let mut replay = Replay::new();
        let hex = "A".repeat(64);
        let row = format!(
            "12-01 09:32:05.023 300 301 I {hex}: 2026-12-01 09:00:00.000 t=1700000000000 up=123 \
             src=aa aacompact v=1 seq=6 vid=800x465 reg=800x465 surf=800x465 dpi=160"
        );
        replay
            .feed(
                Route {
                    basic: true,
                    detail: true,
                },
                row.as_bytes(),
            )
            .unwrap();
        let rows = replay.finish().unwrap();
        for stream in [&rows.events, &rows.nav, &rows.detail, &rows.sessions] {
            assert!(!stream.windows(hex.len()).any(|v| v == hex.as_bytes()));
        }
        assert!(std::str::from_utf8(&rows.detail)
            .unwrap()
            .contains("<HEX>: aacompact v=1 "));
    }

    #[test]
    fn fifo_cuts_only_whole_lines_and_counts_lost_rows() {
        let mut lines = Lines::<12>::default();
        for line in [
            b"abcd".as_slice(),
            b"12",
            b"abc",
            b"zzzz",
            b"ABCDEFGHIJKLM",
            b"01",
        ] {
            lines.append(line);
            assert!(lines.bytes.len() <= 12);
        }
        assert_eq!(lines.dropped, 3);
        assert_eq!(lines.bytes, b"abc\nzzzz\n01\n");
    }
}
