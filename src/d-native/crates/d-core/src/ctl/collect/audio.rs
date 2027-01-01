// SPDX-License-Identifier: GPL-3.0-or-later
//! Observe the filtered bytes during USB export. No new polling, log files or
//! locks in either projection process. Only timestamps, bounded counts and
//! fixed labels leave this module. An observation is not proof of a dropout.
use crate::{incident, logd, sys::tz::Zone};
use std::{
    collections::VecDeque,
    fmt::Write as _,
    io::{self, Write},
};

const CONTEXT: usize = 768;
const ALERTS: usize = 96;
const MAX_LINE: usize = 768;
type Stamp = [u8; 18];

#[derive(Clone, Copy, Eq, PartialEq, Ord, PartialOrd)]
struct Mark {
    stamp: Stamp,
    code: &'static str,
}

impl Mark {
    fn alert(self) -> bool {
        matches!(
            self.code,
            "pcm_xrun"
                | "pcm_xrun_bucket"
                | "cp_pcm_retry"
                | "cp_pcm_open_failed"
                | "cp_wait_error"
                | "cp_wait_6709"
        )
    }

    // A calendar transition or a large clock jump never links two events.
    fn since(self, other: Self) -> Option<u32> {
        fn pair(a: Stamp, i: usize) -> u32 {
            u32::from(a[i] - b'0') * 10 + u32::from(a[i + 1] - b'0')
        }
        fn ms(a: Stamp) -> u32 {
            ((pair(a, 6) * 60 + pair(a, 9)) * 60 + pair(a, 12)) * 1000
                + pair(a, 15) * 10
                + u32::from(a[17] - b'0')
        }
        if self.stamp[..5] != other.stamp[..5] {
            return None;
        }
        ms(self.stamp)
            .checked_sub(ms(other.stamp))
            .filter(|n| *n <= 5000)
    }
}

#[derive(Default)]
pub(super) struct Timeline {
    marks: VecDeque<Mark>,
    alerts: VecDeque<Mark>,
    dropped: u32,
    xrun: u32,
    late: u32,
    samples: u32,
    active: u32,
    unknown: u32,
    // Existing, sparse supervisor samples; not instantaneous CPU usage or
    // evidence of memory pressure at a particular playback event.
    wait_us: u64,
    delay_unknown: u32,
    max_gap_ms: u32,
    peak_aa_kib: u32,
    peak_cp_kib: u32,
    zone: Option<Zone>,
}

#[derive(Default)]
pub(super) struct Lines {
    line: Vec<u8>,
    skip: bool,
}

impl Lines {
    // A partial write or split cached block can cut a UTF-8 sequence or a
    // timestamp anywhere. Discard an oversized row in full, including its tail.
    pub(super) fn feed(&mut self, dst: &mut Timeline, bytes: &[u8]) {
        for part in bytes.split_inclusive(|b| *b == b'\n') {
            let tail = part.strip_suffix(b"\n");
            let data = tail.unwrap_or(part);
            if data.len() > MAX_LINE - self.line.len() {
                self.skip = true;
            }
            if !self.skip {
                if tail.is_some() && self.line.is_empty() {
                    dst.observe(data);
                } else {
                    self.line.extend_from_slice(data);
                    if tail.is_some() {
                        dst.observe(&self.line);
                    }
                }
            }
            if tail.is_some() {
                self.line.clear();
                self.skip = false;
            }
        }
    }
}

// Borrow the existing stream, including gzip's decoded and masked bytes.
// An incomplete final log line is deliberately omitted.
pub(super) struct Tap<'a, W: ?Sized> {
    timeline: Option<&'a mut Timeline>,
    lines: Lines,
    inner: &'a mut W,
}
impl<'a, W: Write + ?Sized> Tap<'a, W> {
    pub(super) fn new(out: &'a mut W, timeline: Option<&'a mut Timeline>) -> Self {
        Self {
            inner: out,
            timeline,
            lines: Lines::default(),
        }
    }
}
impl<W: Write + ?Sized> Write for Tap<'_, W> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let n = self.inner.write(bytes)?;
        if let Some(t) = &mut self.timeline {
            if let Some(chunk) = bytes.get(..n) {
                self.lines.feed(t, chunk);
            }
        }
        Ok(n)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

pub(super) fn include(name: &str) -> bool {
    let plain = name.strip_suffix(".gz").unwrap_or(name);
    let base = plain
        .rsplit_once('.')
        .filter(|(_, ext)| matches!(ext.as_bytes(), [b'0'..=b'9']))
        .map_or(plain, |(base, _)| base);
    matches!(
        base,
        "detail.txt" | "events.txt" | "sessions.txt" | "pcm-long.stats" | "conn.txt"
    )
}

fn number(row: &[u8], key: &[u8]) -> Option<u32> {
    let raw = row
        .split(u8::is_ascii_whitespace)
        .find_map(|s| s.strip_prefix(key))?;
    std::str::from_utf8(raw).ok()?.parse().ok()
}

fn label(row: &[u8]) -> Option<&'static str> {
    let body = row.get(19..)?;
    if let Some(rest) = body.strip_prefix(b"sess v=1 proto=") {
        return Some(match () {
            _ if rest.starts_with(b"av ev=focus why=request ") => "focus_request",
            _ if rest.starts_with(b"av ev=focus why=abandon ") => "focus_abandon",
            _ if rest.starts_with(b"cp ev=focus why=held ") => "cp_focus",
            _ if rest.starts_with(b"cp ev=pcm why=worker_start ") => "cp_worker_start",
            _ if rest.starts_with(b"cp ev=pcm why=worker_stop ") => "cp_worker_stop",
            _ if rest.starts_with(b"cp ev=audio why=pcm_write ") => "cp_pcm_retry",
            _ if rest.starts_with(b"cp ev=audio why=pcm_open_fail ") => "cp_pcm_open_failed",
            _ if rest.starts_with(b"cp ev=audio why=wait_status a=-6709 ") => "cp_wait_6709",
            _ if rest.starts_with(b"cp ev=audio why=wait_status a=-") => "cp_wait_error",
            _ if rest.starts_with(b"cp ev=end why=finalized ") => "cp_end",
            _ if rest.starts_with(b"aa ev=end why=disconnect ") => "aa_end",
            _ => return None,
        });
    }
    let mut fields = body
        .split(u8::is_ascii_whitespace)
        .filter(|s| !s.is_empty());
    let tag = fields.nth(3)?;
    let tag = tag.strip_suffix(b":")?;
    if !crate::is_one_of(tag, &[
        b"GalReceiver",
        b"AAProjection",
        b"CarPlayService",
        b"CarPlay_",
        b"TccCarPlay",
        b"DanpungPCM",
        b"DanpungLane",
    ]) {
        return None;
    }
    let (_, _, msg) = crate::health::text_route(row)?;
    if msg.starts_with(b"aatcp v=1 ") {
        return Some(
            match msg
                .split(|b| *b == b' ')
                .find_map(|x| x.strip_prefix(b"ev="))?
            {
                part if part == b"listen" => "tcp_listen",
                part if part == b"accept" => "tcp_accept",
                part if part == b"callback" => "tcp_connected",
                b"down" => "tcp_disconnected",
                _ => return None,
            },
        );
    }
    // DanpungAutoProjection.notePlay(). One row for each way an automatic play attempt ends.
    if tag == b"DanpungLane" {
        let row = msg.strip_prefix(b"src=aa aaplay v=1 ")?;
        return Some(match number(row, b"res=")? {
            1 => "aa_play_sent",
            2 => "aa_play_already",
            3 => "aa_play_off",
            4 => "aa_play_not_resumed",
            5 | 6 => "aa_play_cancelled",
            7 | 9 => "aa_play_retry",
            8 => "aa_play_blocked",
            10 => "aa_play_refused",
            _ => "aa_play_failed",
        });
    }
    if tag == b"CarPlay_" {
        return Some(
            if msg.starts_with(b"[ DipoService ] onAudioStreamStart() MainHigh : Media : ") {
                "cp_media_callback"
            } else if msg.starts_with(b"[ DipoService ] onAudioStreamStart() Alt : ") {
                "cp_alt_callback"
            } else {
                return None;
            },
        );
    }
    let code = incident::signal(tag, msg)?;
    match code {
        "media_start" | "media_stop" | "media_thread_start" | "media_thread_stop"
        | "nav_audio_start" | "nav_audio_stop" | "nav_focus_start" | "nav_focus_stop"
        | "guidance_start" | "guidance_stop" | "phone_play_allowed" | "phone_play_blocked"
        | "tcp_listen" | "tcp_accept" | "wifi_up" | "wifi_down" | "aa_connected" | "pcm_xrun"
        | "aa_focus_gain" | "aa_focus_release"
        | "cp_audio_start" | "cp_audio_stop" | "cp_pcm_retry" => Some(code),
        _ => None,
    }
}

impl Timeline {
    fn push(&mut self, mark: Mark) {
        let (ring, limit) = if mark.alert() {
            (&mut self.alerts, ALERTS)
        } else {
            (&mut self.marks, CONTEXT)
        };
        if ring.back() == Some(&mark) {
            return;
        }
        if ring.len() >= limit {
            ring.pop_front();
            self.dropped = self.dropped.saturating_add(1);
        }
        ring.push_back(mark);
    }

    fn observe(&mut self, row: &[u8]) {
        if row.starts_with(b"v=1 wall_ms=") {
            self.pcm(row);
        } else if row.starts_with(b"up=") {
            if let Some(data) = row
                .splitn(2, |b| *b == b' ')
                .nth(1)
                .and_then(|s| s.strip_prefix(b"resources v=1 "))
            {
                for field in data.split(|b| *b == b' ') {
                    let (target, value) = if let Some(value) = field.strip_prefix(b"sink=") {
                        (&mut self.peak_aa_kib, value)
                    } else if let Some(value) = field.strip_prefix(b"dipo=") {
                        (&mut self.peak_cp_kib, value)
                    } else {
                        continue;
                    };
                    let rss = value
                        .split(|b| *b == b'/')
                        .nth(3)
                        .and_then(|v| std::str::from_utf8(v).ok())
                        .and_then(|s| s.parse::<u32>().ok());
                    if let Some(n) = rss.filter(|n| *n <= 4_194_304) {
                        *target = (*target).max(n);
                    }
                }
            }
        } else if let Some(prefix) = row.get(..18) {
            if let Some(code) = label(row) {
                if logd::valid_stamp(prefix) {
                    if let Ok(stamp) = prefix.try_into() {
                        self.push(Mark { stamp, code });
                    }
                }
            }
        }
    }

    fn pcm(&mut self, row: &[u8]) {
        let (Some(samples), Some(active), Some(late), Some(unknown), Some(xrun)) = (
            number(row, b"samples="),
            number(row, b"active="),
            number(row, b"late="),
            number(row, b"unknown="),
            number(row, b"xrun_samples="),
        ) else {
            return;
        };
        if samples == 0
            || samples > 1024
            || [active, late, unknown, xrun]
                .into_iter()
                .any(|x| x > samples)
        {
            return;
        }
        self.samples = self.samples.saturating_add(samples);
        self.active = self.active.saturating_add(active);
        self.unknown = self.unknown.saturating_add(unknown);
        self.late = self.late.saturating_add(late);
        self.xrun = self.xrun.saturating_add(xrun);
        self.max_gap_ms = self
            .max_gap_ms
            .max(number(row, b"max_gap_ms=").unwrap_or(0));
        match (
            number(row, b"run_delay_us="),
            number(row, b"run_delay_unknown="),
        ) {
            (Some(delay), Some(missing)) if missing < samples => {
                self.wait_us = self.wait_us.saturating_add(u64::from(delay));
                self.delay_unknown = self.delay_unknown.saturating_add(missing);
            }
            _ => self.delay_unknown = self.delay_unknown.saturating_add(samples),
        }
        if late == 0 && xrun == 0 {
            return;
        }
        let Some(wall) = row
            .split(|b| *b == b' ')
            .find_map(|x| x.strip_prefix(b"wall_ms="))
            .and_then(|s| std::str::from_utf8(s).ok())
            .and_then(|s| s.parse::<u64>().ok())
        else {
            return;
        };
        let Ok(sec) = i32::try_from(wall / 1000) else {
            return;
        };
        if sec <= 0 {
            return;
        }
        let (day, clock) = self
            .zone
            .get_or_insert_with(Zone::system)
            .stamp(sec, (wall % 1000) as u32 * 1_000_000);
        if let Ok(stamp) = <[u8; 18]>::try_from(format!("{day} {clock}").as_bytes()) {
            if late > 0 {
                self.push(Mark {
                    stamp,
                    code: "sampler_late_bucket",
                });
            }
            if xrun > 0 {
                self.push(Mark {
                    stamp,
                    code: "pcm_xrun_bucket",
                });
            }
        }
    }

    pub(super) fn merge_incident(&mut self, snapshot: Self) {
        for mark in snapshot.marks.into_iter().chain(snapshot.alerts) {
            self.push(mark);
        }
        self.dropped = self.dropped.saturating_add(snapshot.dropped);
    }

    pub(super) fn render(&mut self) -> Option<String> {
        if self.marks.is_empty() && self.alerts.is_empty() && self.samples == 0 {
            return None;
        }
        let mut rows = Vec::from(std::mem::take(&mut self.marks));
        rows.extend(self.alerts.drain(..));
        // Android's threadtime omits the year. Keep Dec -> Jan in order
        // across New Year for a single collection.
        let wrap = rows.iter().any(|m| m.stamp.starts_with(b"12-"))
            && rows.iter().any(|m| m.stamp.starts_with(b"01-"));
        rows.sort_unstable_by_key(|m| (!wrap || !m.stamp.starts_with(b"12-"), *m));
        rows.dedup();
        let mut text = format!(
            "audio_timeline=1 rows={} signals={} dropped={}\n\
            pcm samples={} active={} unknown={} late={} xrun_samples={}\n\
            # Observations only. ! = check this signal. Audible gap unconfirmed.\n\
            # Bucket times are sample window ends. Sampler delays are not PCM underruns.\n\
            # Same-time duplicates collapsed. +ms is time since a signal within 5s.\n",
            rows.len(),
            rows.iter().filter(|m| m.alert()).count(),
            self.dropped,
            self.samples,
            self.active,
            self.unknown,
            self.late,
            self.xrun
        );
        let _ = writeln!(
            text,
            "pcm_sample_max_gap_ms={} run_delay_us={} run_delay_unknown={}",
            self.max_gap_ms, self.wait_us, self.delay_unknown
        );
        for (key, peak) in [("aa", self.peak_aa_kib), ("cp", self.peak_cp_kib)] {
            if peak > 0 {
                let _ = writeln!(text, "{key}_observed_peak_rss_kib={peak}");
            }
        }
        let mut anchor = None;
        for mark in rows {
            let Ok(stamp) = std::str::from_utf8(&mark.stamp) else {
                continue;
            };
            let signal = if mark.alert() {
                anchor = Some(mark);
                '!'
            } else {
                ' '
            };
            let _ = write!(text, "{stamp} {signal} {}", mark.code);
            if let Some(ms) = anchor.and_then(|a| mark.since(a)) {
                let _ = write!(text, " +{ms}ms");
            }
            text.push('\n');
        }
        Some(text)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const PLAY: &[u8] = b"06-02 10:00:00.460  123  456 I CarPlay_: [ DipoService ] onAudioStreamStart() MainHigh : Media : 44100\n";
    const WAIT: &[u8] =
        b"06-02 10:00:00.100 sess v=1 proto=cp ev=audio why=wait_status a=-6709 b=102 c=1 w=-\n";
    const NAV: &[u8] =
        b"06-02 10:02:30.000   345  678 I GalReceiver: [AudioPlayer]OnStart streamType=14\n";

    #[test]
    fn reads_split_writes_in_order_and_distinguishes_guide_from_warning() {
        let mut t = Timeline::default();
        let mut output = Vec::new();
        let input = [PLAY, WAIT, WAIT, NAV].concat();
        let mut tap = Tap::new(&mut output, Some(&mut t));
        for chunk in input.chunks(3) {
            tap.write_all(chunk).unwrap();
        }
        assert_eq!(output, input);
        let text = t.render().unwrap();
        assert!(text.contains("rows=3 signals=1 dropped=0"), "{text}");
        assert!(text.contains("! cp_wait_6709 +0ms"));
        assert!(text.contains("cp_media_callback +360ms"));
        assert!(text.ends_with("nav_audio_start\n"));
    }
    #[test]
    fn private_fields_and_oversize_lines_cannot_become_records() {
        let mut t = Timeline::default();
        let mut lines = Lines::default();
        lines.feed(&mut t, &vec![b'X'; MAX_LINE + 10]);
        lines.feed(&mut t, WAIT);
        lines.feed(
            &mut t,
            b"00-xx 00:00:00.000 sess v=1 proto=cp ev=audio why=wait_status a=-6709 \n",
        );
        lines.feed(&mut t, b"06-02 10:00:00.101 I private-address\n");
        assert!(t.render().is_none());
        lines.feed(
            &mut t,
            b"up=11.2 resources v=1 sink=6123/123/567/83456/12 dipo=1924/738/40/94912/23\n",
        );
        lines.feed(&mut t,b"06-02 10:00:00.101 sess v=1 proto=cp ev=audio why=wait_status a=-6709 private-address\n");
        lines.feed(&mut t,b"v=1 wall_ms=1700000000000 samples=25 active=8 late=1 unknown=1 xrun_samples=0 raw=secret\n");
        let text = t.render().unwrap();
        assert!(text.contains("samples=25 active=8 unknown=1 late=1 xrun_samples=0"));
        assert!(!text.contains("private") && !text.contains("secret"));
        assert!(
            text.contains("aa_observed_peak_rss_kib=83456")
                && text.contains("cp_observed_peak_rss_kib=94912")
        );
        assert!(!text.contains("6123") && !text.contains("1924"));
        assert!(text.contains("sampler_late_bucket") && !text.contains("! sampler"));
    }
    #[test]
    fn noisy_stream_cannot_evict_all_alerts_or_exceed_bounds() {
        let mut t = Timeline::default();
        t.observe(WAIT);
        for n in 0..CONTEXT + 25 {
            t.push(Mark {
                stamp: *b"12-21 12:11:04.001",
                code: if n % 2 == 0 {
                    "nav_audio_start"
                } else {
                    "nav_audio_stop"
                },
            });
        }
        assert_eq!(t.marks.len(), CONTEXT);
        assert_eq!(t.alerts.len(), 1);
        assert_eq!(t.dropped, 25);
    }
    #[test]
    fn autoplay_outcome_sits_between_connection_and_focus_requests() {
        let mut t = Timeline::default();
        let mut lines = Lines::default();
        for (ms, row) in [
            ("100", "AAProjection: GalConnectionSession : Wireless << setGpmStatus: 6"),
            ("700", "DanpungLane: src=aa aaplay v=1 gen=3 try=1 res=1 step=4 ms=1604 wl=0 guard=65 focus=1 held=1 play=0"),
            ("710", "AAProjection: AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = GAIN(1)"),
            ("900", "AAProjection: AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = RELEASE(4)"),
            ("950", "DanpungLane: src=aa aaplay v=1 gen=4 try=1 res= step=0"),
            ("960", "DanpungLane: src=aa navstop v=1 live=1 release=1 res=1"),
        ] {
            lines.feed(&mut t, format!("06-02 10:00:01.{ms} 844 4073 I {row}\n").as_bytes());
        }
        let text = t.render().unwrap();
        let marks: Vec<_> = text.lines().filter(|l| l.starts_with("06-02")).map(|l| l.rsplit(' ').next().unwrap()).collect();
        assert_eq!(marks, ["aa_connected", "aa_play_sent", "aa_focus_gain", "aa_focus_release"], "{text}");
    }
    #[test]
    fn normal_and_compressed_detail_keep_the_same_evidence_and_payload() {
        use super::super::{
            gzip::{gzip_decode, gzip_encode},
            render_tapped, Format,
        };
        let mut normal = Timeline::default();
        let mut plain = Vec::new();
        render_tapped(
            NAV,
            "detail.txt",
            Format::Detail,
            &mut plain,
            Some(&mut normal),
        )
        .unwrap();
        let mut zipped = Timeline::default();
        let mut output = Vec::new();
        render_tapped(
            gzip_encode(NAV).as_slice(),
            "detail.txt.1.gz",
            Format::DetailGz,
            &mut output,
            Some(&mut zipped),
        )
        .unwrap();
        assert_eq!(gzip_decode(&output, 8192).unwrap(), plain);
        let expected = normal.render().unwrap();
        assert!(expected.contains("nav_audio_start"));
        assert_eq!(zipped.render().unwrap(), expected);
    }
}
