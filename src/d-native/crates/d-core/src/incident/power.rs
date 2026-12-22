// SPDX-License-Identifier: GPL-3.0-or-later
//! Classify a late GPM heartbeat only after the *same* receiver has shut
//! down its display, audio and video. No phone id, new hook or wakeup.
use super::summary::aa_ping;

#[derive(Clone, Copy, Default, PartialEq)]
enum Phase {
    #[default]
    Running,
    PowerDown,
    AudioStopped,
    Standby,
    Stopped,
}

#[derive(Default)]
pub(crate) struct AaShutdown {
    pid: i32,
    since: u32,
    screen_off: bool,
    phase: Phase,
}

impl AaShutdown {
    // The four field traces spanned 19.91–38.42 s. Never carry an older
    // shutdown across the recorder window, a clock step, or a new receiver.
    pub(crate) fn observe(&mut self, tag: &[u8], pid: i32, msg: &[u8], now: u32) -> bool {
        if !matches!(tag, b"AAProjection" | b"GalReceiver") || pid <= 0 {
            return false;
        }
        if self.pid != pid || now.wrapping_sub(self.since) > super::WINDOW_MS {
            *self = Self::default();
        }
        match (tag, msg) {
            (b"AAProjection", b"GalReceiverService : onPowerStatusChanged: 2") => {
                if self.phase == Phase::Running {
                    self.pid = pid;
                    self.since = now;
                    self.phase = Phase::PowerDown;
                }
            }
            (b"AAProjection", b"GalReceiverService : mScreenReceiver = ACTION_SCREEN_OFF") => {
                // The first screen-off can precede status 2. Require a
                // confirmation while the power-down is actually in progress.
                if self.phase != Phase::Running {
                    self.screen_off = true;
                }
            }
            (b"GalReceiver", b"[AudioSink]playbackStop") if self.phase == Phase::PowerDown => {
                self.phase = Phase::AudioStopped;
            }
            (b"AAProjection", b"GalReceiverService : onPowerStatusChanged: 6") => {
                if self.phase == Phase::AudioStopped {
                    self.phase = Phase::Standby;
                }
            }
            (b"GalReceiver", b"[VideoSink]playbackStop()") if self.phase == Phase::Standby => {
                self.phase = Phase::Stopped;
            }
            (b"AAProjection", msg)
                if msg.starts_with(b"GalReceiverService : onPowerStatusChanged:")
                    || msg.starts_with(b"GalReceiverService : ==> onDisconnected")
                    || msg.starts_with(b"GalReceiverService : ==> onStartCommand")
                    || msg.starts_with(b"GalConnectionSession : Wireless << setGpmStatus: 6") =>
            {
                *self = Self::default();
            }
            (b"AAProjection", b"GalReceiverService : mScreenReceiver = ACTION_SCREEN_ON"
                | b"GalReceiver : start" | b"GalReceiver : stop")
            | (b"GalReceiver", b"[AudioSink]playbackStart" | b"[VideoSink]playbackStart()") => {
                *self = Self::default();
            }
            (b"AAProjection", _) if self.phase == Phase::Stopped && self.screen_off => {
                return aa_ping(msg);
            }
            _ => {}
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use crate::incident::{Cause, Detector};
    const STOP: [(&[u8], &[u8]); 5] = [
        (b"AAProjection", b"GalReceiverService : onPowerStatusChanged: 2"),
        (b"AAProjection", b"GalReceiverService : mScreenReceiver = ACTION_SCREEN_OFF"),
        (b"GalReceiver", b"[AudioSink]playbackStop"),
        (b"AAProjection", b"GalReceiverService : onPowerStatusChanged: 6"),
        (b"GalReceiver", b"[VideoSink]playbackStop()"),
    ];
    const PING: &[u8] = b"GalReceiver : AA ping timed out!! [3000]ms has been passed.";
    fn sequence(skip: Option<usize>) -> Detector {
        let mut d = Detector::default();
        for (i, (tag, msg)) in STOP.iter().enumerate() {
            if Some(i) != skip {
                assert_eq!(d.observe(tag, 4, 7, msg, 1_000 + i as u32 * 800), None);
            }
        }
        d
    }
    #[test]
    fn all_shutdown_evidence_required_and_no_other_cause_hidden() {
        for i in 0..STOP.len() {
            assert_eq!(sequence(Some(i)).observe(b"AAProjection", 5, 7, PING, 20_000), Some(Cause::AaPing));
        }
        let mut d = sequence(None);
        assert_eq!(d.observe(b"AAProjection", 5, 7, PING, 39_000), None);
        assert_eq!(d.observe(b"GalReceiver", 6, 7, super::super::summary::CODEC, 39_010), Some(Cause::AaCodec));
        assert_eq!(d.observe(b"AAProjection", 5, 7, PING, 61_001), Some(Cause::AaPing));
        assert_eq!(sequence(None).observe(b"AAProjection", 5, 12, PING, 20_000), Some(Cause::AaPing));
        assert_eq!(sequence(None).observe(b"AAProjection", 5, 7, PING, 900), Some(Cause::AaPing));
    }
    #[test]
    fn resuming_rearms_even_if_the_previous_ping_was_late() {
        for (tag, msg) in [
            (b"AAProjection".as_slice(), b"GalReceiverService : onPowerStatusChanged: 0".as_slice()),
            (b"AAProjection", b"GalReceiverService : mScreenReceiver = ACTION_SCREEN_ON"),
            (b"GalReceiver", b"[AudioSink]playbackStart"),
            (b"GalReceiver", b"[VideoSink]playbackStart()"),
            (b"AAProjection", b"GalReceiver : start"),
        ] {
            let mut d = sequence(None);
            assert_eq!(d.observe(b"AAProjection", 5, 7, PING, 30_000), None);
            d.observe(tag, 4, 7, msg, 30_100);
            assert_eq!(d.observe(b"AAProjection", 5, 7, PING, 30_300), Some(Cause::AaPing));
        }
    }
}
