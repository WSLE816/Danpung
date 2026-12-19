// SPDX-License-Identifier: GPL-3.0-or-later
//! Wireless AA milestones. Never forward the original line or a network endpoint.
//! The listener can be reused over several GPM attempts. Flags are observations
//! in this attempt only. A missing "accepted" log alone cannot prove a TCP failure.

use super::{millis, num, ranged, root, trim_start, Ln, B};
use std::io::Read;

#[derive(Default)]
pub(super) struct Monitor {
    attempt: u32,
    pid: i32,
    gpm: i32,
    peak: i32,
    wifi: Option<bool>,
    wifi_at: i32,
    listen: bool,
    accepted: bool,
    callback: bool,
}

#[derive(Clone, Copy)]
enum Event {
    Gpm(i32),
    Listen,
    Wifi(bool),
    Accept,
    CreateFail,
    BindFail,
    ListenFail,
    AcceptFail,
    Reject,
    Callback,
    Rfcomm,
    Down,
}

// V039/V040 native receiver diagnostics. Keep only the milestone; socket return
// values may be descriptors rather than errno and are never copied to the log.
fn native_error(msg: &[u8]) -> Option<Event> {
    let (event, value) = if let Some(server) = msg.strip_prefix(b"initServer() - ") {
        let mut parts = server.splitn(2, |c| *c == b' ');
        let kind = match parts.next()? {
            b"create" => Event::CreateFail,
            b"bind" => Event::BindFail,
            b"listen" => Event::ListenFail,
            _ => return None,
        };
        (kind, parts.next()?.strip_prefix(b"server socket failed ")?)
    } else {
        let listen = msg.strip_prefix(b"runWirelessListenThread() - ")?;
        // The receiver spells "shuld" this way. A rejected socket is not an accept.
        if let Some(fd) = listen.strip_prefix(b"accepted but shuld be closed: ") {
            return ranged(trim_start(fd), 0, 1_048_575).then_some(Event::Reject);
        }
        (Event::AcceptFail, listen.strip_prefix(b"accept failed: ")?)
    };
    ranged(trim_start(value), -4095, 4095).then_some(event)
}

pub(crate) fn listen_failure(msg: &[u8]) -> bool {
    matches!(native_error(msg), Some(Event::CreateFail | Event::BindFail | Event::ListenFail))
}

fn event(line: &Ln) -> Option<Event> {
    let m = line.msg.as_slice();
    match line.tag.as_slice() {
        b"GalReceiver" if matches!(line.level.as_slice(), b"I" | b"W" | b"E") => {
            if line.level != b"I" {
                return native_error(m);
            }
            if let Some(code) = m.strip_prefix(b"initServer() - listen server socket ok - ") {
                return (trim_start(code) == b"0").then_some(Event::Listen);
            }
            if let Some(fd) = m.strip_prefix(b"runWirelessListenThread() - accepted ok: ") {
                return ranged(trim_start(fd), 0, 1_048_575).then_some(Event::Accept);
            }
            native_error(m)
        }
        b"AAProjection" if matches!(line.level.as_slice(), b"V" | b"D" | b"I" | b"W" | b"E") => {
            if let Some(status) = m.strip_prefix(b"GalConnectionSession : Wireless << setGpmStatus: ") {
                return ranged(status, 0, 6).then(|| Event::Gpm(num(status)));
            }
            if let Some(b) = m.strip_prefix(b"WirelessExplorer : ") {
                let b = trim_start(b);
                if b == b"rfcommDisconnect" {
                    return Some(Event::Rfcomm);
                }
                let result = b.strip_prefix(b"Connection status STATUS_")?;
                return (!result.is_empty() && result.iter().all(|c| c.is_ascii_uppercase() || *c == b'_'))
                    .then_some(Event::Wifi(result == b"SUCCESS"));
            }
            if let Some(b) = m.strip_prefix(b"WifiTransport : onConnectedCallback call ") {
                return (trim_start(b) == b"onConnected").then_some(Event::Callback);
            }
            (m == b"WifiTransport : onDisconnectedCallback call onDisconnected").then_some(Event::Down)
        }
        _ => None,
    }
}

impl Monitor {
    pub(super) fn observe(&mut self, line: &Ln, live: bool) -> Option<B> {
        let ev = event(line)?;
        let now = millis(&line.stamp);
        let pid = num(&line.pid);
        if pid <= 0 {
            return None;
        }
        let same = self.pid == pid;
        // accept() can fail when GPM closes the listener after switching away.
        if !same
            && matches!(
                ev,
                Event::Gpm(0 | 1 | 4..=6) | Event::Rfcomm | Event::Down | Event::AcceptFail | Event::Reject
            )
        {
            return None;
        }
        if !same || matches!(ev, Event::Gpm(2) if self.gpm > 2) || matches!(ev, Event::Gpm(3) if self.gpm > 3) {
            *self = Self {
                attempt: self.attempt % 99_999_999 + 1,
                pid,
                ..Self::default()
            };
        }
        let event = match ev {
            Event::Gpm(s) => {
                self.gpm = s;
                self.peak = self.peak.max(s);
                match s {
                    0 | 1 => "end",
                    2 => "start",
                    _ => "gpm",
                }
            }
            Event::Listen => {
                self.listen = true;
                "listen"
            }
            Event::Wifi(ok) => {
                self.wifi_at = now;
                self.wifi = Some(ok);
                "wifi"
            }
            Event::Accept => {
                self.accepted = true;
                "accept"
            }
            Event::CreateFail => "createfail",
            Event::BindFail => "bindfail",
            Event::ListenFail => "listenfail",
            Event::AcceptFail => "acceptfail",
            Event::Reject => "reject",
            Event::Callback => {
                self.callback = true;
                "callback"
            }
            // The Bluetooth control socket can close while projection continues.
            Event::Rfcomm => "bt",
            Event::Down => "down",
        };
        let ms = now - self.wifi_at;
        let ms = if self.wifi.is_some() && (0..=600_000).contains(&ms) {
            ms
        } else {
            -1
        };
        // Limit procfs reads to transition points. GPM 2/3/4/5 are often just milliseconds apart.
        let (tables, tcp) = if !live || matches!(ev, Event::Gpm(2..=5) | Event::Callback) {
            (-1, -1)
        } else {
            snapshot(pid)
        };
        let row = format!(
            "aatcp v=1 try={} ev={} wifi={} listen={} accept={} cb={} gpm={} peak={} ms={} tables={} tcp={}",
            self.attempt,
            event,
            self.wifi.map_or(-1, i32::from),
            self.listen as u8,
            self.accepted as u8,
            self.callback as u8,
            self.gpm,
            self.peak,
            ms,
            tables,
            tcp,
        );
        if matches!(ev, Event::Gpm(0 | 1) | Event::Down) {
            self.pid = 0;
        }
        Some(row.into_bytes())
    }
}

// Read only exact local port 40515 rows belonging to the emitting app UID.
// State bits are a point-in-time hint, independent of the receiver's accept callback.
// 1 LISTEN, 2 SYN_RECV, 4 ESTABLISHED, 8 closing. No address, UID or descriptor is stored.
fn states(data: &[u8], uid: &[u8]) -> Option<i32> {
    let mut lines = data.split(|c| *c == b'\n');
    if !trim_start(lines.next()?).starts_with(b"sl ") || !data.ends_with(b"\n") {
        return None;
    }
    let mut mask = 0;
    for line in lines {
        let mut fields = line.split(|c| c.is_ascii_whitespace()).filter(|f| !f.is_empty());
        let Some(local) = fields.nth(1) else { continue };
        if !local.ends_with(b":9E43") {
            continue;
        }
        let Some(state) = fields.nth(1) else { continue };
        if fields.nth(3) != Some(uid) {
            continue;
        }
        mask |= match state {
            b"0A" => 1,
            b"03" | b"0C" => 2,
            b"01" => 4,
            b"04" | b"05" | b"06" | b"08" | b"09" | b"0B" => 8,
            _ => 0,
        };
    }
    Some(mask)
}

fn snapshot(pid: i32) -> (i32, i32) {
    let Ok(status) = std::fs::read(root(&format!("/proc/{pid}/status"))) else {
        return (0, -1);
    };
    let uid = status
        .split(|b| *b == b'\n')
        .find_map(|row| row.strip_prefix(b"Uid:"))
        .and_then(|u| u.split(|b| b.is_ascii_whitespace()).filter(|v| !v.is_empty()).nth(1));
    let Some(uid) = uid.filter(|u| ranged(u, 1, i32::MAX)) else {
        return (0, -1);
    };
    let (mut tables, mut mask) = (0, 0);
    let mut data = Vec::new();
    for (bit, path) in [(1, "/proc/net/tcp"), (2, "/proc/net/tcp6")] {
        let Ok(file) = std::fs::File::open(root(path)) else { continue };
        data.clear();
        if file.take(65537).read_to_end(&mut data).is_err() || data.len() > 65536 {
            continue;
        }
        if let Some(bits) = states(&data, uid) {
            tables |= bit;
            mask |= bits;
        }
    }
    (tables, if tables == 0 { -1 } else { mask })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::logd::{export_line, BasicFilter, Filter, Start, BASIC_TAG_SPEC};

    #[test]
    fn socket_bits_use_local_port_and_same_uid_only() {
        let header = "  sl  local_address rem_address   st tx_queue tr tm->when retrnsmt uid\n";
        let mut table = header.to_owned();
        for (local, remote, state, uid) in [
            ("00000000:9E43", "00000000:0000", "0A", 11000),
            ("0100007F:9E43", "0200007F:0010", "03", 11000),
            ("0100007F:0102", "0200007F:9E43", "01", 11000),
            ("0100007F:9E43", "0200007F:0010", "01", 12000),
            ("0100007F:1B58", "0200007F:0010", "08", 11000),
        ] {
            table += &format!("  0: {local} {remote} {state} 0:0 0:0 0 {uid} 0 42\n");
        }
        assert_eq!(states(table.as_bytes(), b"11000"), Some(3));
        assert_eq!(states(table.as_bytes(), b"12000"), Some(4));
        assert_eq!(states(table.as_bytes(), b"13000"), Some(0));
        assert_eq!(states(table.trim_end().as_bytes(), b"11000"), None);
        assert_eq!(states(b"", b"11000"), None);
        let v6 = format!(
            "{header}  1: {0}:9E43 {0}:0000 0A 0:0 0:0 0 11000\n  2: {0}:9E43 {0}:0010 08 0:0 0:0 0 11000\n",
            "0".repeat(32)
        );
        assert_eq!(states(v6.as_bytes(), b"11000"), Some(9));
    }

    #[test]
    fn native_errors_are_normalized_and_shutdown_is_not_an_attempt() {
        let dir = std::env::temp_dir().join(format!("dcore-wireless-errors-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
        let mut feed = |msg: &str| {
            let raw = format!("12-16 18:40:57.560 9999999 8 {msg}");
            basic.feed_line(raw.as_bytes()).unwrap();
        };
        let start = "D AAProjection: GalConnectionSession : Wireless << setGpmStatus: 2";
        let end = "D AAProjection: GalConnectionSession : Wireless << setGpmStatus: 1";
        feed(start);
        for row in [
            "E GalReceiver: initServer() - create server socket failed -1",
            "W GalReceiver: initServer() - bind server socket failed 98",
            "I GalReceiver: initServer() - listen server socket failed -99",
            "E GalReceiver: runWirelessListenThread() - accept failed:  -1",
            "E GalReceiver: runWirelessListenThread() - accepted but shuld be closed:  12345",
        ] {
            feed(row);
            feed(&format!("{row} private"));
        }
        feed("E GalReceiver: initServer() - bind server socket failed 00098");
        feed("E GalReceiver: runWirelessListenThread() - accepted but shuld be closed:  -1");
        feed("E GalReceiver: runWirelessListenThread() - accept failed:  00:01:02:03:04:05");
        feed("E Other: initServer() - listen server socket failed -1");
        feed(end);
        // A closed listener can report a late error during normal GPM shutdown.
        feed("E GalReceiver: runWirelessListenThread() - accept failed:  -1");
        feed("E GalReceiver: runWirelessListenThread() - accepted but shuld be closed:  12345");
        feed(start);
        assert_eq!(basic.finish(None), 0);
        let text = std::fs::read_to_string(dir.join("events.txt")).unwrap();
        for forbidden in ["private", "server socket", "runWireless", "00:01:", "12345", "-99"] {
            assert!(!text.contains(forbidden));
        }
        let rows: Vec<_> = text.lines().filter(|row| row.contains("aatcp v=1 ")).collect();
        let events = ["start", "createfail", "bindfail", "listenfail", "acceptfail", "reject", "end", "start"];
        assert_eq!(rows.len(), events.len());
        for (row, event) in rows.iter().zip(events) {
            assert!(row.contains(&format!("ev={event} wifi=-1 listen=0 accept=0 cb=0")));
            assert_eq!(export_line("events.txt", row.as_bytes()), row.as_bytes());
        }
        assert!(rows[7].contains("try=2 ev=start"));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn retry_and_success_survive_usb_export_without_identifiers() {
        assert!(BASIC_TAG_SPEC.contains(&("GalReceiver", 4)));
        let dir = std::env::temp_dir().join(format!("dcore-wireless-tcp-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
        let mut feed = |at: &str, msg: &str| {
            let raw = format!("12-16 {at} 9999999 8 {msg}");
            basic.feed_line(raw.as_bytes()).unwrap();
        };
        let start = "D AAProjection: GalConnectionSession : Wireless << setGpmStatus: 2";
        let wait = "D AAProjection: GalConnectionSession : Wireless << setGpmStatus: 3";
        let wifi = "I AAProjection: WirelessExplorer : \tConnection status STATUS_SUCCESS";
        let bt = "D AAProjection: WirelessExplorer : rfcommDisconnect";
        let end = "D AAProjection: GalConnectionSession : Wireless << setGpmStatus: 1";
        feed(
            "18:40:56.150",
            "D AAProjection: GalConnectionSession : USB << setGpmStatus: 3",
        );
        feed(
            "18:40:56.200",
            "I GalReceiver: runWirelessListenThread() - accepted ok:  12345 00:22:33:44:55:66",
        );
        feed(
            "18:40:56.300",
            "I GalReceiver: initServer() - listen server socket ok -  0 private",
        );
        feed(
            "18:40:56.400",
            "I AAProjection: WirelessExplorer : \tConnection status STATUS_SUCCESS name: private",
        );
        feed(
            "18:40:56.500",
            "I CarPlayService: WirelessExplorer : \tConnection status STATUS_SUCCESS",
        );
        feed(
            "18:40:56.600",
            "I AAProjection: WirelessExplorer : \tWifiStartResponse status = STATUS_SUCCESS",
        );
        feed("18:40:57.050", start);
        feed("18:40:57.550", wait);
        feed("18:40:57.560", "I GalReceiver: initServer() - listen server socket ok -  0");
        feed("18:40:58.370", wifi);
        feed("18:41:30.660", bt);
        feed("18:41:30.670", end);
        feed("18:41:30.970", start);
        feed("18:41:31.160", wait);
        feed("18:41:31.670", wifi);
        feed(
            "18:41:31.690",
            "I GalReceiver: runWirelessListenThread() - accepted ok:  12345",
        );
        feed(
            "18:41:31.690",
            "D AAProjection: WifiTransport : onConnectedCallback call  onConnected",
        );
        feed(
            "18:41:31.700",
            "D AAProjection: GalConnectionSession : Wireless << setGpmStatus: 4",
        );
        feed(
            "18:41:31.710",
            "D AAProjection: GalConnectionSession : Wireless << setGpmStatus: 5",
        );
        feed(
            "18:41:32.180",
            "D AAProjection: GalConnectionSession : Wireless << setGpmStatus: 6",
        );
        feed("18:42:00.000", bt);
        feed(
            "18:42:01.000",
            "D AAProjection: WifiTransport : onDisconnectedCallback call onDisconnected",
        );
        feed("18:42:01.100", end);
        assert_eq!(basic.finish(None), 0);
        let text = std::fs::read_to_string(dir.join("events.txt")).unwrap();
        assert!(!text.contains("private") && !text.contains("00:22") && !text.contains("12345"));
        assert!(text.contains("systemevent v=1 domain=12 event=7 a=2 b=6"));
        let rows: Vec<_> = text.lines().filter(|row| row.contains("aatcp v=1 ")).collect();
        assert_eq!(rows.len(), 16);
        assert!(rows[3].contains("try=1 ev=wifi wifi=1 listen=1 accept=0 cb=0 gpm=3 peak=3 ms=0"));
        assert!(rows[5].contains("try=1 ev=end wifi=1 listen=1 accept=0 cb=0 gpm=1 peak=3 ms=32300"));
        assert!(rows[9].contains("try=2 ev=accept wifi=1 listen=0 accept=1 cb=0 gpm=3 peak=3 ms=20"));
        assert!(rows[13].contains("gpm=6 peak=6 ms=510"));
        assert!(rows[15].contains("ev=down wifi=1 listen=0 accept=1 cb=1 gpm=6 peak=6"));
        for row in rows {
            assert_eq!(export_line("events.txt", row.as_bytes()), row.as_bytes());
        }
        std::fs::remove_dir_all(dir).unwrap();
    }
}
