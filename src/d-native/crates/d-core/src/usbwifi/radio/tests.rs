use super::*;

fn a(kind: u16, v: &[u8]) -> Vec<u8> {
    let n = v.len() + 4;
    let mut raw = Vec::from((n as u16).to_le_bytes());
    raw.extend(kind.to_le_bytes());
    raw.extend(v);
    raw.resize((n + 3) & !3, 0);
    raw
}
fn report(low: &[u8], high: &[u8]) -> Vec<u8> {
    let mut bands = vec![];
    if !low.is_empty() {
        bands.extend(a(0, low));
    }
    if !high.is_empty() {
        bands.extend(a(1, high));
    }
    [a(1, &4u32.to_le_bytes()), a(22 | 0x8000, &bands)].concat()
}
fn low() -> Vec<u8> {
    let mut ht = [0; 16];
    ht[0] = 255;
    ht[1] = 255;
    [
        a(1, &a(1, &a(1, &2412u32.to_le_bytes()))),
        a(3, &ht),
        a(4, &[0x42, 0]),
    ]
    .concat()
}
fn high(rx: u8, tx: u8) -> Vec<u8> {
    [
        a(1, &a(1, &a(1, &5180u32.to_le_bytes()))),
        a(7, &[rx, 255, 0, 0, tx, 255, 0, 0]),
        a(8, &[32, 0, 0, 0]),
    ]
    .concat()
}
fn he(kind: u16, bit: u8, mcs: u8) -> Vec<u8> {
    let mut phy = [0u8; 11];
    phy[0] = bit;
    let data = [a(1, &a(kind, &[])), a(3, &phy), a(4, &[mcs, 255, mcs, 255])].concat();
    let mhz = if bit == 2 { 2412u32 } else { 5180u32 };
    [a(1, &a(1, &a(1, &mhz.to_le_bytes()))), a(9, &a(1, &data))].concat()
}
#[test]
fn dual_band_and_both_directions_are_required() {
    let ac = report(&low(), &high(250, 250));
    assert_eq!(grade(4, &ac), Grade::Ac);
    for end in 0..ac.len() {
        assert_eq!(grade(4, &ac[..end]), Grade::Unknown);
    }
    assert_eq!(grade(999, &ac), Grade::Unknown);
    assert_eq!(grade(4, &[ac.clone(), ac].concat()), Grade::Unknown);
    assert_eq!(grade(4, &report(&low(), &[])), Grade::Low("dual"));
    assert_eq!(grade(4, &report(&[], &high(250, 250))), Grade::Low("dual"));
    assert_eq!(
        grade(4, &report(&low(), &high(254, 250))),
        Grade::Low("streams")
    );
    assert_eq!(
        grade(4, &report(&low(), &high(250, 254))),
        Grade::Low("streams")
    );
    assert_eq!(
        grade(4, &report(&low(), &high(245, 245))),
        Grade::Low("phy")
    );
    let mut ht = low();
    ht[12..16].copy_from_slice(&5180u32.to_le_bytes());
    assert_eq!(grade(4, &report(&low(), &ht)), Grade::Low("ht"));
    assert_eq!(grade(4, &report(&low(), &low())), Grade::Unknown);
    assert_eq!(grade(4, &report(&low(), &high(192, 192))), Grade::Ac);
    let sta_only = [report(&low(), &high(250, 250)), a(32, &a(2, &[]))].concat();
    assert_eq!(grade(4, &sta_only), Grade::NoAp);
    let disabled = a(
        1,
        &a(1, &[a(1, &5180u32.to_le_bytes()), a(2, &[])].concat()),
    );
    assert_eq!(grade(4, &report(&low(), &disabled)), Grade::NoAp);
    assert_eq!(grade(4, &report(&low(), &[1])), Grade::Unknown);
}
#[test]
fn ax_requires_ap_mcs11_and_width_in_each_band() {
    let ax = he(3, 2, 250);
    assert_eq!(grade(4, &report(&ax, &he(3, 4, 250))), Grade::Ax);
    assert_eq!(grade(4, &report(&ax, &he(3, 0, 250))), Grade::Low("phy"));
    assert_eq!(grade(4, &report(&ax, &he(3, 4, 254))), Grade::Low("phy"));
    assert_eq!(grade(4, &report(&ax, &he(2, 4, 250))), Grade::Unknown);
}
#[test]
fn manager_and_log_use_the_same_capability_decision() {
    let d = Device {
        net: "wlan0".into(),
        ifindex: 7,
        phy: None,
        usb: true,
        physical: None,
        id: Some((0x0bda, 0xb812)),
        driver: "88x2bu".into(),
    };
    for (measured, expected, log) in [
        (
            grade(4, &report(&low(), &high(250, 250))),
            "권장 사양 충족 · AC1200급 이상",
            "class=AC1200+",
        ),
        (
            grade(4, &report(&he(3, 2, 250), &he(3, 4, 250))),
            "권장 사양 충족 · AX1800급 이상",
            "class=AX1800+",
        ),
        (
            grade(4, &report(&low(), &[])),
            "권장 사양 미달 · 2.4/5 GHz 듀얼밴드 필요",
            "dual_band_required",
        ),
        (
            grade(4, &report(&low(), &high(250, 254))),
            "권장 사양 미달 · 2×2 이상 필요",
            "two_streams_required",
        ),
        (
            Grade::Low("phy"),
            "권장 사양 미달 · AC1200 또는 AX1800급 이상 필요",
            "below_AC1200_AX1800",
        ),
        (Grade::NoAp, "AP 사용 불가", "ap_unavailable"),
        (Grade::Unknown, "사양 확인 필요", "check_AC1200_AX1800"),
    ] {
        let text = d.display(measured);
        assert!(text.starts_with(&format!("out={expected}")));
        assert!(text.contains("RTL88X2BU 계열 · wlan0"));
        assert!(text.contains("USB 0BDA:B812 · 드라이버 88x2bu"));
        assert!(d.report(measured).contains(log));
    }
}

#[test]
fn stock_managed_usb_hotplug_and_export() {
    use std::os::unix::fs::symlink;
    let tmp = std::env::temp_dir().join(format!("dp-radio-{}", std::process::id()));
    fs::create_dir(&tmp).unwrap();
    let net = tmp.join("net");
    assert!(diagnostic(&net, false).contains("읽지 못했습니다"));
    let wlan = net.join("wlan0");
    let usb = tmp.join("usb2/2-1");
    let dev = usb.join("2-1:1.0");
    fs::create_dir_all(&wlan).unwrap();
    fs::create_dir_all(&dev).unwrap();
    fs::write(usb.join("idVendor"), "0bda\n").unwrap();
    fs::write(usb.join("idProduct"), "c811\n").unwrap();
    fs::write(usb.join("serial"), "NEVER-EXPORT").unwrap();
    fs::write(wlan.join("ifindex"), "3\n").unwrap();
    symlink(&dev, wlan.join("device")).unwrap();
    symlink("/drivers/8821cu", dev.join("driver")).unwrap();
    symlink(&wlan, net.join("eth0")).unwrap();
    let mut inv = Inventory::default();
    let items = inv.changes(&net, 0);
    assert_eq!(items.len(), 1);
    let entry = &items[0];
    assert!(entry.contains("if=wlan0 bus=usb vid=0bda usbpid=c811 driver=8821cu"));
    assert!(entry.ends_with("warn=two_streams_required") && !entry.contains("NEVER"));
    let display = diagnostic(&net, false);
    assert!(display.contains("권장 사양 미달 · 2×2 이상 필요"));
    assert!(display.contains("RTL8821CU 계열"));
    assert!(!display.contains("NEVER") && !display.contains("eth0"));
    let line = format!("up=130.15 wifiusb v=1 {entry}");
    assert_eq!(
        crate::logd::export_line("conn.txt", line.as_bytes()).as_ref(),
        line.as_bytes()
    );
    assert!(inv.changes(&net, 1).is_empty());
    let alt = net.join("rtwlan0");
    fs::create_dir(&alt).unwrap();
    fs::write(alt.join("ifindex"), "2\n").unwrap();
    symlink(&dev, alt.join("device")).unwrap();
    assert!(inv.changes(&net, 1).is_empty());
    assert_eq!(diagnostic(&net, false).matches("0BDA:C811").count(), 1);
    fs::remove_file(alt.join("device")).unwrap();
    fs::write(usb.join("idProduct"), "bad-value").unwrap();
    let change = inv.changes(&net, 2);
    assert_eq!(change.len(), 2);
    assert!(change[1].contains("class=unknown") && !change[1].contains("bad-value"));
    assert!(diagnostic(&net, false).contains("USB ID 미확인"));
    assert!(!diagnostic(&net, false).contains("bad-value"));
    fs::remove_file(wlan.join("device")).unwrap();
    assert_eq!(inv.changes(&net, 3), vec!["if=wlan0 removed=1"]);
    assert!(diagnostic(&net, false).contains("감지되지 않았습니다"));
    let live = diagnostic(&net, true);
    assert!(live.contains("AP 사용 중") && !live.contains("드라이버를 확인"));
    let sdio = tmp.join("platform/mmc0/mmc0:0001:1");
    fs::create_dir_all(&sdio).unwrap();
    symlink(&sdio, wlan.join("device")).unwrap();
    for active in [false, true] {
        let text = diagnostic(&net, active);
        assert!(text.contains("차량 Wi-Fi 감지") && !text.contains("드라이버를 확인"));
    }
    assert_eq!(interface("wlx001122334455"), Some("wlx"));
    assert_eq!(interface("rtwlan100"), Some("rtwlan100"));
    fs::remove_dir_all(tmp).unwrap();
}

#[test]
fn unbound_device_is_never_graded_or_promoted_to_an_ap() {
    let tmp = std::env::temp_dir().join(format!("dp-pending-{}", std::process::id()));
    let node = tmp.join("2-1.3");
    fs::create_dir_all(&node).unwrap();
    fs::write(node.join("idVendor"), "0bda\n").unwrap();
    fs::write(node.join("serial"), "NEVER-EXPORT").unwrap();
    for (pid, label) in [
        ("b812", "RTL88X2BU"),
        ("b851", "RTL8851BU"),
        ("b832", "RTL8852BU"),
        ("8179", "RTL8188EU"),
    ] {
        fs::write(node.join("idProduct"), pid).unwrap();
        let text = pending(&tmp);
        assert!(text.contains(label) && text.contains("WLAN 미생성"));
        assert!(!text.contains("충족") && !text.contains("NEVER"));
    }
    let mut inv = Inventory::default();
    assert!(inv.unbound_changes(&tmp, false, true).is_empty());
    let first = vec!["vid=0bda usbpid=8179 family=rtl8188eu warn=no_wlan".to_string()];
    assert_eq!(inv.unbound_changes(&tmp, true, false), first);
    assert!(inv.unbound_changes(&tmp, true, false).is_empty());
    assert_eq!(inv.unbound_changes(&tmp, true, true), first);
    let line = format!("up=272.98 wifipending v=1 {}", first[0]);
    assert_eq!(
        crate::logd::export_line("conn.txt", line.as_bytes()).as_ref(),
        line.as_bytes()
    );
    assert!(inv.unbound_changes(&tmp, false, false).is_empty());
    assert_eq!(inv.unbound_changes(&tmp, true, false), first);
    // An unplug/replug can leave the same USB slot occupied by a hub or a phone.
    // Never infer the adapter from the previous occupant or write a USB descriptor.
    fs::write(node.join("bDeviceClass"), "09\n").unwrap();
    assert!(pending(&tmp).is_empty());
    assert_eq!(inv.unbound_changes(&tmp, true, false), vec!["cleared=1"]);
    fs::write(node.join("bDeviceClass"), "00\n").unwrap();
    fs::write(node.join("idVendor"), "04e8").unwrap();
    fs::write(node.join("idProduct"), "6860").unwrap();
    assert!(pending(&tmp).is_empty());
    assert!(inv.unbound_changes(&tmp, true, false).is_empty());
    assert_eq!(fs::read_to_string(node.join("idProduct")).unwrap(), "6860");
    fs::write(node.join("idVendor"), "0bda").unwrap();
    fs::write(node.join("idProduct"), "8179").unwrap();
    assert_eq!(inv.unbound_changes(&tmp, true, false), first);
    fs::write(node.join("idProduct"), "1a2b").unwrap();
    assert_eq!(inv.unbound_changes(&tmp, true, false), vec!["cleared=1"]);
    assert!(inv.unbound_changes(&tmp, true, false).is_empty());
    assert!(pending(&tmp).is_empty());
    fs::remove_dir_all(tmp).unwrap();
}

#[test]
fn unknown_or_conflicting_ids_cannot_certify_performance() {
    let mut device = Device {
        net: "rtwlan0".into(),
        ifindex: 3,
        phy: None,
        usb: true,
        physical: None,
        id: Some((0x0bda, 0xb851)),
        driver: "rtl8851bu".into(),
    };
    assert_eq!(
        device.assessment(Grade::Unknown),
        (Grade::Low("streams"), "id")
    );
    assert_eq!(device.assessment(Grade::NoAp), (Grade::NoAp, "phy"));
    device.driver = "88x2bu".into();
    assert_eq!(device.family(), "unknown");
    assert_eq!(
        device.assessment(Grade::Unknown),
        (Grade::Unknown, "unknown")
    );
    device.id = None;
    assert_eq!(device.family(), "rtl88x2bu");
    assert_eq!(
        device.assessment(Grade::Unknown),
        (Grade::Unknown, "unknown")
    );
    device.id = Some((0x0bda, 0xb812));
    assert_eq!(
        device.assessment(Grade::Unknown),
        (Grade::Unknown, "unknown")
    );
    device.id = Some((0x0bda, 0xb832));
    device.driver = "rtl8851bu".into();
    assert_eq!(device.family(), "unknown");
    assert_eq!(
        device.assessment(Grade::Unknown),
        (Grade::Unknown, "unknown")
    );
    device.driver = "rtw89_8852bu".into();
    assert_eq!(device.family(), "rtl8852bu");
    assert_eq!(
        device.assessment(Grade::Unknown),
        (Grade::Unknown, "unknown")
    );
    assert_eq!(device.assessment(Grade::Ax), (Grade::Ax, "phy"));
}
