// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;

fn frame(role: u8, name: &str, issued: u64) -> [u8; 32] {
    let mut bytes = [0; 32];
    bytes[..4].copy_from_slice(b"DPW1");
    bytes[4] = role;
    bytes[5] = name.len() as u8;
    bytes[8..16].copy_from_slice(&issued.to_be_bytes());
    bytes[16..16 + name.len()].copy_from_slice(name.as_bytes());
    if !name.is_empty() {
        bytes[31] = 7;
    }
    bytes
}

#[test]
fn allow_only_fresh_recognized_lease_frames() {
    let valid = frame(1, "wlan0", 1000);
    assert_eq!(decode(&frame(2, "tether", 1000), 1000), Some(Pulse::Ap("tether", true, 7)));
    assert_eq!(decode(&frame(1, "tether", 1000), 1000), None);
    assert_eq!(decode(&valid, 999), Some(Pulse::Ap("wlan0", false, 7)));
    assert_eq!(
        decode(&frame(2, "rtwlan0", 1111), 1200),
        Some(Pulse::Ap("rtwlan0", true, 7))
    );
    for (i, want) in [
        (0, Pulse::Wait),
        (3, Pulse::Absent),
        (4, Pulse::Client),
        (5, Pulse::Idle),
        (6, Pulse::Invalid),
        (7, Pulse::Park),
    ] {
        assert_eq!(decode(&frame(i, "", 1000), 1500), Some(want));
        assert_eq!(decode(&frame(i, "wlan0", 1000), 1500), None);
    }
    assert_eq!(decode(&valid, 3999), Some(Pulse::Ap("wlan0", false, 7)));
    for t in [0, 899, 4000, 4700, u64::MAX] {
        assert!(decode(&valid, t).is_none());
    }
    for bad in [
        frame(1, "rtwlan0", 999),
        frame(1, "wlan1", 999),
        frame(2, "eth0", 999),
        frame(2, "p2p0", 999),
        frame(2, "wlan0+", 999),
        frame(2, "../wlan0", 999),
        frame(2, "", 999),
        frame(8, "", 999),
        frame(2, "wlan0", 0),
    ] {
        assert!(decode(&bad, 1000).is_none());
    }
    let mut zero = valid;
    zero[31] = 0;
    assert!(decode(&zero, 1000).is_none());
    for i in [0, 1, 2, 3, 5, 6, 7, 16, 21, 22, 27, 28] {
        let mut corrupt = valid;
        corrupt[i] = 0xff;
        assert!(decode(&corrupt, 1000).is_none());
    }
}

#[test]
fn continuous_absence_and_hotplug() {
    let mut gate = Absence::default();
    for t in (0..NOTICE_MS).step_by(1000) {
        assert!(!gate.confirmed(t, true));
    }
    assert!(gate.confirmed(NOTICE_MS, true));
    assert!(!gate.confirmed(NOTICE_MS + 1000, false));
    assert!(!gate.confirmed(NOTICE_MS + 2000, true));
    assert!(!gate.confirmed(NOTICE_MS * 2 + 2000, true));
    assert!(!gate.confirmed(100, true));
    for t in 1..=150 {
        assert!(!gate.confirmed(t * 1000, t % 24 != 0));
    }
}

#[test]
fn network_directory_ambiguity_is_not_absence() {
    let tmp = std::env::temp_dir().join(format!("danpung-wlan-absent-{}", std::process::id()));
    assert!(!no_wifi(&tmp));
    fs::create_dir(&tmp).unwrap();
    assert!(!no_wifi(&tmp));
    for name in ["lo", "eth0", "usb0"] {
        fs::create_dir(tmp.join(name)).unwrap();
    }
    assert!(no_wifi(&tmp));
    for name in ["wlan0", "rtwlan0", "wlx0123456789ab", "p2p0", "softap1"] {
        fs::create_dir(tmp.join(name)).unwrap();
        assert!(!no_wifi(&tmp));
        fs::remove_dir(tmp.join(name)).unwrap();
    }
    fs::create_dir(tmp.join("usb0/phy80211")).unwrap();
    assert!(!no_wifi(&tmp));
    fs::remove_dir_all(tmp).unwrap();
}

#[test]
fn summaries_are_redacted_and_expire() {
    let s = Status {
        mode: "usb",
        aa: State::Applied,
        cp: State::Allowed,
        family: 6,
        interface: "",
    };
    let value = s.encode(1000);
    assert_eq!(Status::parse(&value, 1000), Some(s));
    assert_eq!(Status::parse(&value, 12999), Some(s));
    assert!(Status::parse(&value, 13000).is_none());
    assert!(Status::parse(&value, 999).is_none());
    assert_eq!(s.log(), "wifiproj v=1 ap=usb aa=active cp=pass cpip=6");
    assert!(s.display().contains("AA 예외 적용 · CP 기본 허용 (IPv6)"));
    let line = format!("up=130.15 {}", s.log());
    assert_eq!(
        crate::logd::export_line("conn.txt", line.as_bytes()).as_ref(),
        line.as_bytes()
    );
    for bad in [
        "1;1000;usb;pass;active;6;EXTRA",
        "1;1000;usb;active;missing;0",
        "1;1000;unknown;pass;pass;0",
        "1;1000;missing;SECRET;off;0",
        "1;1000;missing;off;off;4",
        "1;1000;usb;active;off;6\nout=BAD",
        "1;1000;missing;off;off;0;",
    ] {
        assert!(Status::parse(bad, 1000).is_none());
    }
    for name in ["tether", "wlan0", "rtwlan0", "wlx012345abcdef"] {
        let current = Status { interface: interface_class(name), ..s };
        assert_eq!(Status::parse(&current.encode(1000), 1000), Some(current));
        let line = format!("up=131.42 {}", current.log());
        assert_eq!(crate::logd::export_line("conn.txt", line.as_bytes()).as_ref(), line.as_bytes());
        if matches!(name, "tether" | "wlan0") {
            assert!(current.display().contains(name));
        } else {
            assert!(current.display().contains("휴대폰"));
            assert!(line.ends_with("iface=other") && !line.contains(name));
        }
    }
    for bad in ["1;1000;missing;off;off;0;tether","1;1000;stock;pass;pass;6;wlan0",
                "1;1000;usb;pass;pass;6;wlx012345abcdef","1;1000;usb;pass;pass;6;tether;extra"] {
        assert!(Status::parse(bad,1000).is_none());
    }
    let missing = Status::parse("1;1000;missing;off;off;0", 1000).unwrap();
    assert!(missing.display().contains("JMK Wi-Fi Driver"));
    assert!(missing.display().contains(GUIDE));
    assert!(ALERT.contains(GUIDE.strip_prefix("https://").unwrap()));
}

#[test]
fn truncated_pipe_and_peer_shutdown_revoke() {
    use std::io::Write;
    let (read, mut write) = std::io::pipe().unwrap();
    let mut pump = File::from(read.as_fd().try_clone_to_owned().unwrap());
    let bytes = frame(2, "rtwlan0", 5000);
    write.write_all(&bytes).unwrap();
    let mut out = [0; 32];
    assert!(read_frame(&mut pump, &mut out, FRESH_MS));
    assert_eq!(out, bytes);
    write.write_all(&bytes[..12]).unwrap();
    drop(write);
    assert!(!read_frame(&mut pump, &mut out, FRESH_MS));
}
