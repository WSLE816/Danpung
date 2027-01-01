// SPDX-License-Identifier: GPL-3.0-or-later
//! Read-only wireless milestones. Never link an AP-wide DHCP event to a phone
//! or infer a renewal from a request/ack pair alone.

use super::{cat, diag_int, millis, num, trim_start, Ln, B};

// dnsmasq 2.51 formats its configured pool lifetime as e.g. 3d or 1h30m.
// This is not necessarily the option 51 value negotiated by an individual client.
fn pool_seconds(mut duration: &[u8]) -> Option<i32> {
    let mut total = 0;
    let mut previous = i32::MAX;
    while !duration.is_empty() {
        let at = duration.iter().position(|c| !c.is_ascii_digit())?;
        let (digits, suffix) = duration.split_at(at);
        let (&unit, rest) = suffix.split_first()?;
        let factor = match unit {
            b'd' => 86400,
            b'h' => 3600,
            b'm' => 60,
            b's' => 1,
            _ => return None,
        };
        if factor >= previous || !diag_int(digits, 0, 366) || num(digits) * factor >= previous {
            return None;
        }
        total += num(digits) * factor;
        previous = factor;
        duration = rest;
    }
    (1..=366 * 86400).contains(&total).then_some(total)
}

fn dhcp(msg: &[u8]) -> Option<B> {
    if let Some(range) = msg.strip_prefix(b"DHCP, IP range ") {
        let mut fields = range.split(|c| *c == b' ');
        let ip = |s: &[u8]| std::str::from_utf8(s).ok()?.parse::<std::net::Ipv4Addr>().ok();
        let first = ip(fields.next()?)?;
        if fields.next()? != b"--"
            || ip(fields.next()?.strip_suffix(b",")?)? < first
            || fields.next()? != b"lease"
            || fields.next()? != b"time"
        {
            return None;
        }
        let seconds = pool_seconds(fields.next()?)?;
        return fields
            .next()
            .is_none()
            .then(|| format!("apdhcp v=1 ev=pool seconds={seconds}").into_bytes());
    }
    // Drop the entire interface/endpoint/name portion instead of masking it.
    let (verb, rest) = msg.split_at(msg.iter().position(|c| *c == b'(')?);
    let end = rest.iter().position(|c| *c == b')')?;
    if !(2..=16).contains(&end)
        || !rest.get(1..end)?.iter().all(|c| c.is_ascii_alphanumeric() || b"._-".contains(c))
        || !rest.get(end..)?.starts_with(b") ")
        || rest.len() <= end + 2
    {
        return None;
    }
    let event: &[u8] = match verb {
        part if part == b"DHCPDISCOVER" => b"discover",
        part if part == b"DHCPOFFER" => b"offer",
        part if part == b"DHCPREQUEST" => b"request",
        part if part == b"DHCPACK" => b"ack",
        part if part == b"DHCPNAK" => b"nak",
        part if part == b"DHCPRELEASE" => b"release",
        part if part == b"DHCPDECLINE" => b"decline",
        _ => return None,
    };
    Some(cat(&[b"apdhcp v=1 ev=", event]))
}

#[derive(Default)]
pub(super) struct Monitor {
    // Both wired and wireless use the same result messages. Attribute only a
    // synchronous decision on the same GPM thread as an explicit wireless check.
    check: Option<(i32, i32, i32)>,
}

impl Monitor {
    pub(super) fn observe(&mut self, line: &Ln, classified: bool) -> Option<B> {
        let msg = line.msg;
        if line.tag == b"dnsmasq" && line.level == b"I" {
            // A CarPlay bootstrap ACK already has its own cpnet stage 7 record.
            return if classified { None } else { dhcp(msg) };
        }
        if line.tag != b"AAProjection" {
            return None;
        }
        // Existing systemevent records keep connectPP, session init, RFCOMM
        // and transport starts. Only add direction and wireless-specific decisions.
        let event: &[u8] = match (line.level, msg) {
            (b"D", b"WirelessExplorer : [MD >> HU] Received start request") => b"phone_request",
            (b"D", b"WirelessExplorer : [HU >> MD] Sent start request") => b"car_request",
            (b"D", b"WirelessExplorer : [HU >> MD] Sent WifiStartResponse [STATUS_SUCCESS]") => b"car_ok",
            (b"W", text) if text.starts_with(b"GalReceiverService : ==> isStartConnection, mode: ") => {
                self.check = None;
                if text != b"GalReceiverService : ==> isStartConnection, mode: 2" {
                    return None;
                }
                self.check = Some((num(line.pid), num(line.tid), millis(line.stamp)));
                b"check"
            }
            (b"E", b"GalConnectionManager : WirelessSession isn't initialized") => self.decision(line, b"uninitialized", false)?,
            (b"D", b"GalReceiverService : Already AA connecting, not start connect!") => self.decision(line, b"busy", true)?,
            (b"W", b"GalReceiverService : Already AA Connected, not start connect!") => self.decision(line, b"connected", true)?,
            (b"D", b"GalReceiverService : current AA start available") => self.decision(line, b"ready", true)?,
            (b"W", text) if trim_start(text.strip_prefix(b"WirelessExplorer : ")?) == b"WifiStartResponse status = STATUS_SUCCESS" => {
                b"phone_ok"
            }
            _ => return None,
        };
        Some(cat(&[b"aaopen v=1 ev=", event]))
    }

    fn decision(&mut self, line: &Ln, ev: &'static [u8], finished: bool) -> Option<&'static [u8]> {
        let (pid, tid, at) = self.check?;
        if pid != num(line.pid) || tid != num(line.tid) {
            return None;
        }
        let elapsed = millis(line.stamp) - at;
        if finished || !(0..=1000).contains(&elapsed) {
            self.check = None;
        }
        (0..=1000).contains(&elapsed).then_some(ev)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::logd::{export_line, BasicFilter, Filter, Start};

    #[test]
    fn pool_duration_is_typed_and_bounded() {
        assert_eq!(pool_seconds(b"3d"), Some(259200));
        assert_eq!(pool_seconds(b"72h"), Some(259200));
        assert_eq!(pool_seconds(b"1h"), Some(3600));
        assert_eq!(pool_seconds(b"12h"), Some(43200));
        assert_eq!(pool_seconds(b"1d2h3m4s"), Some(93784));
        for bad in [
            b"".as_slice(),
            b"-1h",
            b"0s",
            b"1h99m",
            b"1s1s",
            b"1d1w",
            b"1h1d",
            b"1234567890h",
            b"1h ",
            b"367d",
        ] {
            assert_eq!(pool_seconds(bad), None);
        }
        for bad in [
            "DHCP, IP range 192.0.2.1 -- 192.0.2.20, lease time 3d PRIVATE",
            "DHCP, IP range private -- 192.0.2.20, lease time 3d",
            "DHCP, IP range 192.0.2.20 -- 192.0.2.1, lease time 3d",
            "DHCPACK(wlan0)",
            "DHCPACK(wlan 0) PRIVATE",
            "DHCPACK() PRIVATE",
            "not DHCPACK(wlan0) PRIVATE",
        ] {
            assert_eq!(dhcp(bad.as_bytes()), None);
        }
    }

    #[test]
    fn basic_export_keeps_aa_handshake_and_ap_events_without_identities() {
        let dir = std::env::temp_dir().join(format!("dcore-wifi-start-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
        let mut feed = |stamp: &str, row: &str| {
            let line = format!("12-17 09:02:{stamp} 101 {row}");
            basic.feed_line(line.as_bytes()).unwrap();
        };
        let check = "9 W AAProjection: GalReceiverService : ==> isStartConnection, mode: 2";
        let ready = "9 D AAProjection: GalReceiverService : current AA start available";
        for row in [
            "9 I dnsmasq : DHCP, IP range 192.0.2.1 -- 192.0.2.20, lease time 3d",
            "9 D AAProjection: WirelessExplorer : [MD >> HU] Received start request",
            "9 D AAProjection: WirelessExplorer : [HU >> MD] Sent WifiStartResponse [STATUS_SUCCESS]",
            check,
            "9 E AAProjection: GalConnectionManager : WirelessSession isn't initialized",
            "9 D AAProjection: GalReceiverService : Already AA connecting, not start connect!",
            "9 W AAProjection: WirelessExplorer : ==> rfcommDisconnect, Start Wireless Session and Attached, but rfcommDisconnect",
            "9 I AAProjection: GalReceiverService : [PP >> AA] received wireless AA connectPP",
            "9 I AAProjection: GalReceiverService : Wireless ==> initSession",
            "9 D AAProjection: WirelessExplorer : [HU >> MD] Sent start request",
            check,
            "8 D AAProjection: GalReceiverService : current AA start available",
            ready,
            "9 I AAProjection: GalReceiverService : MSG_WIFI_TRANSPORT_INIT",
            "9 W AAProjection: WirelessExplorer : \tWifiStartResponse status = STATUS_SUCCESS",
            "9 D AAProjection: WirelessExplorer : [HU >> MD] Sent start request PRIVATE",
            "9 I AAProjection: WirelessExplorer : [HU >> MD] Sent start request",
            "9 D Other: WirelessExplorer : [HU >> MD] Sent start request",
            "9 W AAProjection: GalReceiverService : ==> isStartConnection, mode: 1",
            ready,
            check,
        ] {
            feed("01.100", row);
        }
        feed("02.101", ready);
        for ev in ["DISCOVER", "OFFER", "REQUEST", "ACK", "NAK", "RELEASE", "DECLINE"] {
            feed(
                "03.010",
                &format!("8 I dnsmasq : DHCP{ev}(wlan0) 192.0.2.1 02:00:00:00:00:55 PRIVATE"),
            );
        }
        assert_eq!(basic.finish(None), 0);
        let text = std::fs::read_to_string(dir.join("events.txt")).unwrap();
        for forbidden in ["PRIVATE", "192.0.", "02:00:00", "wlan0", "WirelessExplorer", "DHCP", "aatcp "] {
            assert!(!text.contains(forbidden));
        }
        for row in text.lines() {
            assert_eq!(export_line("events.txt", row.as_bytes()), row.as_bytes());
        }
        let events = |prefix: &str| {
            text.lines()
                .filter_map(|l| l.split_once(prefix).map(|(_, s)| s))
                .collect::<Vec<_>>()
        };
        assert_eq!(
            events("aaopen v=1 ev="),
            [
                "phone_request",
                "car_ok",
                "check",
                "uninitialized",
                "busy",
                "car_request",
                "check",
                "ready",
                "phone_ok",
                "check"
            ]
        );
        assert_eq!(
            events("apdhcp v=1 ev="),
            [
                "pool seconds=259200",
                "discover",
                "offer",
                "request",
                "ack",
                "nak",
                "release",
                "decline"
            ]
        );
        std::fs::remove_dir_all(dir).unwrap();
    }
}
