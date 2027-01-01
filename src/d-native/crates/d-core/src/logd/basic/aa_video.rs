// SPDX-License-Identifier: GPL-3.0-or-later
//! Milestones of the stock GPM video receiver. A playback restart or a focus
//! change by itself says nothing about a phone process or the content of a frame.

use super::{Ln, B};

pub(super) fn observe(line: &Ln) -> Option<B> {
    if line.tag != b"GalReceiver" || line.level != b"I" {
        return None;
    }
    let ev = milestone(line.msg)?;
    Some(super::cat(&[b"aavideo v=1 ev=", ev]))
}

// Exact, parameter-free V039/V040 signatures only. Never copy a source substring.
pub(crate) fn milestone(msg: &[u8]) -> Option<&'static [u8]> {
    Some(match msg {
        part if part == b"[VideoSink]handleSetup()" => b"setup",
        part if part == b"[VideoSink]setSurface()" => b"surface",
        part if part == b"[VideoSink]handleCodecConfig()" => b"config",
        part if part == b"[GalMediaCodec] GalMediaCodec() - start name:video/avc,type=1,encoder=0" => b"decoder",
        part if part == b"[VideoSink]playbackStart()" => b"play",
        part if part == b"[VideoSink]playbackStop()" => b"stop",
        part if part == b"[VideoSink]shutdown()" => b"shutdown",
        part if part == b"[VideoSink]setVideoFocus() focusMode=1" => b"focus1",
        part if part == b"[VideoSink]setVideoFocus() focusMode=2" => b"focus2",
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use crate::logd::{export_line, BasicFilter, Filter, Start};

    #[test]
    fn only_exact_video_milestones_survive_the_basic_usb_path() {
        let dir = std::env::temp_dir().join(format!("dcore-remote-video-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
        let mut feed = |row: &str| {
            let line = format!("12-16 18:40:57.560 9999999 8 {row}");
            basic.feed_line(line.as_bytes()).unwrap();
        };
        for msg in [
            "[VideoSink]handleSetup()",
            "[VideoSink]setSurface()",
            "[VideoSink]handleCodecConfig()",
            "[GalMediaCodec] GalMediaCodec() - start name:video/avc,type=1,encoder=0",
            "[VideoSink]playbackStart()",
            "[VideoSink]setVideoFocus() focusMode=1",
            "[VideoSink]setVideoFocus() focusMode=2",
            "[VideoSink]playbackStop()",
            "[VideoSink]shutdown()",
        ] {
            feed(&format!("I GalReceiver: {msg}"));
            feed(&format!("I GalReceiver: {msg} private"));
            feed(&format!("I Other: {msg}"));
            feed(&format!("D GalReceiver: {msg}"));
        }
        feed("I GalReceiver: [VideoSink]setVideoFocus() focusMode=10");
        feed("I GalReceiver: [GalMediaCodec] GalMediaCodec() - start name:audio/avc,type=1,encoder=0");
        assert_eq!(basic.finish(None), 0);
        let text = std::fs::read_to_string(dir.join("events.txt")).unwrap();
        for forbidden in ["private", "VideoSink", "GalMediaCodec", "focusMode", "aatcp "] {
            assert!(!text.contains(forbidden));
        }
        let got: Vec<_> = text.lines().map(|row| {
            assert_eq!(export_line("events.txt", row.as_bytes()), row.as_bytes());
            row.split_once("aavideo v=1 ev=").unwrap().1
        }).collect();
        assert_eq!(got, ["setup", "surface", "config", "decoder", "play", "focus1", "focus2", "stop", "shutdown"]);
        std::fs::remove_dir_all(dir).unwrap();
    }
}
