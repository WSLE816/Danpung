// SPDX-License-Identifier: GPL-3.0-or-later
//! Classify a link that ends because the car was switched off. The stock AA
//! and CarPlay apps report every vehicle power status in a row of their own.
use super::summary::aa_ping;

/// The stock heartbeat limit. A ping reported sooner fell silent while the car was on.
const PING_MS: i32 = 3_000;

/// A row that starts with the code of ADM, DELAYMODE, PRESYSTEMOFF or OFF.
fn off(row: &[u8]) -> bool {
    let end = row.iter().position(|b| !b.is_ascii_digit()).unwrap_or(row.len());
    matches!(&row[..end], b"2" | b"6" | b"7" | b"255")
}

/// The first power-off status that one stock app process reported.
#[derive(Default)]
pub(super) struct Off {
    pid: i32,
    since: Option<u32>,
}

impl Off {
    pub(super) fn report(&mut self, pid: i32, row: &[u8], now: u32) {
        if !off(row) {
            self.since = None;
        } else if self.pid != pid || self.since.is_none() {
            *self = Self { pid, since: Some(now) };
        }
    }
    pub(super) fn resume(&mut self) {
        self.since = None;
    }
    pub(super) fn longer(&self, pid: i32, now: u32, limit: i32) -> bool {
        self.pid == pid && self.since.is_some_and(|t| now.wrapping_sub(t) as i32 > limit)
    }
}

#[derive(Default)]
pub(crate) struct AaShutdown(Off);

impl AaShutdown {
    // Stored power-offs span 19.4 to 142.8 s from status 2 to the ping, once
    // 515 s. Music and video need not be active, so their rows prove nothing.
    pub(crate) fn observe(&mut self, tag: &[u8], pid: i32, msg: &[u8], now: u32) -> bool {
        if pid <= 0 {
            return false;
        }
        if tag == b"AAProjection" {
            if let Some(row) = msg.strip_prefix(b"GalReceiverService : onPowerStatusChanged: ") {
                self.0.report(pid, row, now);
                return false;
            }
            if aa_ping(msg) {
                return self.0.longer(pid, now, PING_MS);
            }
        }
        // The service drops its power listener when it is cleaned up. A new
        // session counts as in use even if no status row says so.
        let resumed = match tag {
            part if part == b"AAProjection" => {
                msg == b"GalReceiver : start"
                    || msg == b"GalReceiverService : mScreenReceiver = ACTION_SCREEN_ON"
                    || msg.starts_with(b"GalReceiverService : ==> onStartCommand")
                    || msg.starts_with(b"GalConnectionSession : Wireless << setGpmStatus: 6")
            }
            part if part == b"GalReceiver" => msg == b"[VideoSink]playbackStart()",
            _ => false,
        };
        if resumed {
            self.0.resume();
        }
        false
    }
    pub(super) fn off(&self) -> bool {
        self.0.since.is_some()
    }
}

/// The last power status that PhoneProjection read from the car. It does not depend on
/// log rows that can be lost. Without a clear power-off state an error is recorded.
pub(super) fn vehicle_off() -> bool {
    crate::prop::get("sys.danpung.accobs")
        .is_ok_and(|row| row.strip_prefix("1;").is_some_and(|row| off(row.as_bytes())))
}

#[cfg(test)]
mod tests {
    use crate::incident::{summary::CODEC, Cause, Detector};
    const ADM: &str = "GalReceiverService : onPowerStatusChanged: 2";
    const DELAY: &str = "GalReceiverService : onPowerStatusChanged: 6";
    const SCREEN_OFF: &str = "GalReceiverService : mScreenReceiver = ACTION_SCREEN_OFF";
    const AUDIO_STOP: &str = "[AudioSink]playbackStop";
    const VIDEO_STOP: &str = "[VideoSink]playbackStop()";
    const VIDEO_START: &str = "[VideoSink]playbackStart()";
    const START: &str = "GalReceiver : start";
    const PING: &str = "GalReceiver : AA ping timed out!! [3000]ms has been passed.";

    fn feed(d: &mut Detector, pid: i32, ms: i32, msg: &str) -> Option<Cause> {
        let tag: &[u8] = if msg.starts_with('[') { b"GalReceiver" } else { b"AAProjection" };
        d.observe(tag, 5, pid, msg.as_bytes(), (3_600_000 + ms) as u32)
    }
    /// Rows of one receiver in ms after the first. Returns the verdict on the last.
    fn last(rows: &[(i32, &str)]) -> Option<Cause> {
        let mut d = Detector::default();
        let (end, before) = rows.split_last().unwrap();
        for (ms, msg) in before {
            assert_eq!(feed(&mut d, 7, *ms, msg), None, "{msg}");
        }
        feed(&mut d, 7, end.0, end.1)
    }

    #[test]
    fn a_ping_after_a_stored_power_off_is_not_an_incident() {
        let off = |code| format!("GalReceiverService : onPowerStatusChanged: {code}");
        let (seven, end) = (off(7), off(255));
        // The order and distance of the rows are from vehicle logs.
        let orders: [(&str, &[(i32, &str)]); 7] = [
            ("music and AA on screen", &[(0, ADM), (250, SCREEN_OFF), (800, AUDIO_STOP),
                (5_600, DELAY), (6_700, VIDEO_STOP), (38_000, PING)]),
            ("no music", &[(0, ADM), (0, SCREEN_OFF), (4_200, DELAY), (4_600, VIDEO_STOP),
                (10_900, SCREEN_OFF), (31_620, PING)]),
            ("AA not on screen", &[(0, ADM), (800, AUDIO_STOP), (5_200, DELAY),
                (11_700, SCREEN_OFF), (34_110, PING)]),
            ("phone stays", &[(0, ADM), (1_800, DELAY), (2_800, VIDEO_STOP), (142_800, PING)]),
            ("a sound while off", &[(0, ADM), (800, AUDIO_STOP), (1_000, DELAY), (2_000, VIDEO_STOP),
                (94_000, "[AudioSink]playbackStart"), (95_800, AUDIO_STOP),
                (505_200, &seven), (511_200, &end), (515_030, PING)]),
            ("first row lost", &[(0, DELAY), (800, VIDEO_STOP), (26_390, PING)]),
            ("ping repeated after the end", &[(0, ADM), (800, AUDIO_STOP), (5_600, DELAY),
                (6_700, VIDEO_STOP), (20_000, "GalReceiverService : ==> onDisconnected retry=true"),
                (20_100, "GalReceiver : stop"), (21_000, PING)]),
        ];
        let saved: Vec<_> = orders.iter().filter(|(_, rows)| last(rows).is_some()).map(|o| o.0).collect();
        assert!(saved.is_empty(), "saved as incidents: {saved:?}");
    }

    #[test]
    fn a_link_lost_while_the_car_is_on_stays_an_incident() {
        let ping = Some(Cause::AaPing);
        assert_eq!(last(&[(0, SCREEN_OFF), (5_100, VIDEO_STOP), (25_000, PING)]), ping);
        // The stock limit is 3 s, so this link went silent before the power-off.
        assert_eq!(last(&[(0, ADM), (2_900, PING)]), ping);
        assert_eq!(last(&[(0, ADM), (-500, PING)]), ping);
        // A real loss: the car is on and the phone leaves.
        assert_eq!(last(&[(0, "GalReceiverService : onPowerStatusChanged: 0"), (14_700, START),
            (16_200, VIDEO_START), (26_700, VIDEO_STOP), (38_580, PING)]), ping);
        for resumed in [
            "GalReceiverService : onPowerStatusChanged: 0",
            "GalReceiverService : onPowerStatusChanged: 1",
            "GalReceiverService : onPowerStatusChanged: 5",
            "GalReceiverService : mScreenReceiver = ACTION_SCREEN_ON",
            "GalReceiverService : ==> onStartCommand flags=0",
            "GalConnectionSession : Wireless << setGpmStatus: 6",
            START,
            VIDEO_START,
        ] {
            let rows = [(0, ADM), (5_000, DELAY), (5_100, VIDEO_STOP), (9_000, resumed), (25_000, PING)];
            assert_eq!(last(&rows), ping, "{resumed}");
        }
        // Another process never reported this power-off.
        let mut d = Detector::default();
        assert_eq!(feed(&mut d, 7, 0, ADM), None);
        assert_eq!(feed(&mut d, 12, 25_000, PING), ping);
    }

    #[test]
    fn a_power_off_hides_no_other_cause() {
        let codec = std::str::from_utf8(CODEC).unwrap();
        assert_eq!(last(&[(0, ADM), (5_000, DELAY), (25_000, codec)]), Some(Cause::AaCodec));
    }

    const CP_OFF: &str = "[ DipoService ] onPowerStatusChanged() accStatus: 2 mPrevPowerStatus : 0";
    const CP_DELAY: &str = "[ DipoService ] onPowerStatusChanged() accStatus: 6 mPrevPowerStatus : 2";
    const CP_TIMEOUT: &str = "[ CarPlayService ] onScreenTimeout()";
    const CP_FAILED: &str = "[ CarPlayService ] onSessionFailed()";
    const BEACON: &str = "[AirPlay] Keep alive thread timeout";
    const SENDER: &str = "[AirPlay] ### Sender went dead. Stopping.";

    /// Rows of the CarPlay process 7. Returns the cause of the last row and whether it is explained.
    fn carplay(rows: &[(i32, &str)], pid: i32) -> (Option<Cause>, bool) {
        let mut d = Detector::default();
        let mut result = (None, false);
        for (i, (ms, msg)) in rows.iter().enumerate() {
            let tag: &[u8] = match msg.split(' ').nth(1) {
                Some("CarPlayService") => b"CarPlayService",
                Some("DipoService") => b"CarPlay_",
                _ if msg.starts_with("GalReceiverService") => b"AAProjection",
                _ => b"TccCarPlay",
            };
            let pid = if i + 1 == rows.len() { pid } else { 7 };
            let (msg, at) = (msg.as_bytes(), (3_600_000 + ms) as u32);
            let cause = d.observe(tag, 6, pid, msg, at);
            result = (cause, cause.is_some_and(|c| d.after_power_off(c, pid, msg, at)));
        }
        result
    }

    #[test]
    fn a_carplay_link_that_ends_after_the_power_off_is_explained_by_it() {
        for (ms, row, cause) in [
            (30_001, BEACON, Cause::CpTransport),
            (170_000, BEACON, Cause::CpTransport),
            (60_001, SENDER, Cause::CpTransport),
            (60_001, CP_FAILED, Cause::CpFailed),
            (60_001, CP_TIMEOUT, Cause::CpTimeout),
        ] {
            let both = [(-60, ADM), (0, CP_OFF), (1_790, DELAY), (1_800, CP_DELAY), (ms, row)];
            assert_eq!(carplay(&both, 7), (Some(cause), true), "{row} {ms}");
            // One lost row of each app does not matter. The later status says the same.
            let half = [(0, CP_DELAY), (10, DELAY), (ms, row)];
            assert_eq!(carplay(&half, 7), (Some(cause), true), "{row} {ms}");
        }
    }

    #[test]
    fn a_carplay_link_that_may_have_been_lost_while_the_car_was_on_is_not() {
        // These rows report 30 or 60 s of silence that began before the power-off.
        for (ms, row) in [(30_000, BEACON), (60_000, SENDER), (60_000, CP_FAILED), (60_000, CP_TIMEOUT), (-500, BEACON)] {
            assert!(!carplay(&[(0, ADM), (0, CP_OFF), (1_800, CP_DELAY), (ms, row)], 7).1, "{row} {ms}");
        }
        for on in [
            "[ DipoService ] onPowerStatusChanged() accStatus: 0 mPrevPowerStatus : 6",
            "[ DipoService ] onPowerStatusChanged() accStatus: 1 mPrevPowerStatus : 6",
            "[ DipoService ] onPowerStatusChanged() accStatus: 5 mPrevPowerStatus : 6",
            "[ DipoService ] onPowerStatusChanged() accStatus: ",
            "[ CarPlayService ] onSessionStarted() : transportType(1)",
            "[ CarPlayService ] onScreenStarted()",
            // The CarPlay row can be lost. The other app reports the same change.
            "GalReceiverService : onPowerStatusChanged: 0",
            "GalReceiverService : mScreenReceiver = ACTION_SCREEN_ON",
        ] {
            let rows = [(0, ADM), (0, CP_OFF), (1_800, CP_DELAY), (5_000, on), (100_000, BEACON)];
            assert_eq!(carplay(&rows, 7), (Some(Cause::CpTransport), false), "{on}");
        }
        assert!(!carplay(&[(0, ADM), (100_000, BEACON)], 7).1, "the CarPlay app said nothing");
        assert!(!carplay(&[(0, CP_OFF), (100_000, BEACON)], 7).1, "the Android Auto app said nothing");
        assert!(!carplay(&[(0, ADM), (0, CP_OFF), (100_000, BEACON)], 12).1, "another process");
        let retry = "[TccCarPlayAudioTinyALSA] pcm_write failed retry(0)";
        let rows = [(0, ADM), (0, CP_OFF), (100_000, retry), (101_000, retry), (102_000, retry), (103_000, retry)];
        assert_eq!(carplay(&rows, 7), (Some(Cause::CpAudio), false));
    }
}
