// SPDX-License-Identifier: GPL-3.0-or-later
//! Local, read-only USB Wi-Fi inventory. Advertised radio capabilities are
//! independent of the current AP channel width, link speed and AP owner.
use std::{fs, os::unix::fs::MetadataExt, path::Path};

mod family;
#[cfg(test)]
mod tests;

// nl80211 nested attributes. Reject malformed, duplicate or incomplete fields.
fn attrs(mut data: &[u8]) -> Option<Vec<(u16, &[u8])>> {
    let mut fields = Vec::new();
    while !data.is_empty() {
        let len = u16::from_le_bytes(data.get(..2)?.try_into().ok()?) as usize;
        let kind = u16::from_le_bytes(data.get(2..4)?.try_into().ok()?) & 0x3fff;
        fields.push((kind, data.get(4..len)?));
        data = data.get((len + 3) & !3..)?;
    }
    Some(fields)
}
fn get(data: &[u8], kind: u16) -> Option<&[u8]> {
    let mut matches = attrs(data)?.into_iter().filter(|a| a.0 == kind);
    let first = matches.next()?.1;
    matches.next().is_none().then_some(first)
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum Grade {
    Ac,
    Ax,
    NoAp,
    Low(&'static str),
    Unknown,
}
impl Grade {
    fn summary(self) -> &'static str {
        match self {
            Self::Ac => "권장 사양 충족 · AC1200급 이상",
            Self::Ax => "권장 사양 충족 · AX1800급 이상",
            Self::NoAp => "AP 사용 불가 · 5 GHz 채널 또는 AP 모드 확인",
            Self::Low("dual") => "권장 사양 미달 · 2.4/5 GHz 듀얼밴드 필요",
            Self::Low("streams") => "권장 사양 미달 · 2×2 이상 필요",
            Self::Low(_) => "권장 사양 미달 · AC1200 또는 AX1800급 이상 필요",
            Self::Unknown => "사양 확인 필요 · 무선 정보 부족",
        }
    }

    fn status(self) -> &'static str {
        match self {
            Self::Ac => "class=AC1200+ warn=none",
            Self::Ax => "class=AX1800+ warn=none",
            Self::NoAp => "class=unknown warn=ap_unavailable",
            Self::Low("dual") => "class=below warn=dual_band_required",
            Self::Low("streams") => "class=below warn=two_streams_required",
            Self::Low(_) => "class=below warn=below_AC1200_AX1800",
            Self::Unknown => "class=unknown warn=check_AC1200_AX1800",
        }
    }
}

// Each two-bit field describes one spatial stream. 3 means unsupported.
// Value 2 means VHT MCS 0..9 or HE MCS 0..11 respectively.
fn streams(mcs: &[u8], tx_offset: usize) -> Option<u8> {
    let rx = *mcs.first()?;
    let tx = *mcs.get(tx_offset)?;
    if rx & 3 == 3 || tx & 3 == 3 {
        return None;
    }
    if (rx >> 2) & 3 == 3 || (tx >> 2) & 3 == 3 {
        return Some(1);
    }
    // Three VHT MCS7 streams or three HE MCS9 streams also meet the reference
    // PHY rates. Keep RX and TX requirements independent.
    let enough = |mask: u8| {
        let three = [0, 2, 4].iter().all(|shift| {
            let v = (mask >> shift) & 3;
            v != 3 && (tx_offset == 4 || v >= 1)
        });
        (mask & 15) == 10 || three
    };
    Some(if enough(rx) && enough(tx) { 2 } else { 0 })
}

// None for an unusable reply, false for a band with only disabled channels.
fn available(band: &[u8], range: std::ops::RangeInclusive<u32>) -> Option<bool> {
    let mut known = false;
    for (_, channel) in attrs(get(band, 1)?)? {
        let mhz = u32::from_le_bytes(get(channel, 1)?.try_into().ok()?);
        if range.contains(&mhz) {
            known = true;
            if get(channel, 2).is_none() {
                return Some(true);
            }
        }
    }
    known.then_some(false)
}

fn he_ap(band: &[u8], width_bit: u8) -> Option<bool> {
    for (_, info) in attrs(get(band, 9)?)? {
        // HE capabilities are per interface type; a station-only entry cannot qualify an AP.
        if get(get(info, 1)?, 3).is_none() {
            continue;
        }
        let phy = get(info, 3)?;
        let mcs = get(info, 4)?;
        if phy.len() != 11 || mcs.len() < 4 {
            return None;
        }
        return Some(phy[0] & width_bit != 0 && streams(mcs, 2)? == 2);
    }
    None
}

fn grade(phy: u32, reply: &[u8]) -> Grade {
    let Some(bands) = get(reply, 22) else {
        return Grade::Unknown;
    };
    if get(reply, 1) != Some(phy.to_le_bytes().as_slice())
        || attrs(bands).is_none_or(|items| {
            [0, 1]
                .iter()
                .any(|k| items.iter().filter(|i| i.0 == *k).count() > 1)
        })
    {
        return Grade::Unknown;
    }
    let low = get(bands, 0);
    let high = get(bands, 1);
    let (Some(low), Some(high)) = (low, high) else {
        return if low.and_then(|b| available(b, 2400..=2500)).is_some()
            || high.and_then(|b| available(b, 4900..=5900)).is_some()
        {
            Grade::Low("dual")
        } else {
            Grade::Unknown
        };
    };
    match (available(low, 2400..=2500), available(high, 4900..=5900)) {
        (Some(true), Some(true)) => (),
        (_, Some(false)) => return Grade::NoAp,
        _ => return Grade::Unknown,
    }
    if let Some(modes) = get(reply, 32) {
        if attrs(modes).is_none() || modes.is_empty() {
            return Grade::Unknown;
        }
        if get(modes, 3).is_none() {
            return Grade::NoAp;
        }
    }
    let he5 = he_ap(high, 4);
    if let Some(five) = he5 {
        return match (five, he_ap(low, 2)) {
            (true, Some(true)) => Grade::Ax,
            (true, None) => Grade::Unknown,
            _ => Grade::Low("phy"),
        };
    }
    // Conservative comparison line for Wi-Fi 5: HT40 with 2 streams on 2.4 GHz
    // and short GI VHT80 MCS9 in both directions on 5 GHz.
    let (Some(mcs), Some(cap)) = (get(high, 7), get(high, 8)) else {
        return if get(high, 4).is_some()
            && get(high, 7).is_none()
            && get(high, 8).is_none()
            && get(high, 9).is_none()
        {
            Grade::Low("ht")
        } else {
            Grade::Unknown
        };
    };
    if mcs.len() != 8 || cap.len() != 4 {
        return Grade::Unknown;
    }
    let Some(nss) = streams(mcs, 4) else {
        return Grade::Unknown;
    };
    if get(high, 9).is_some() && he5.is_none() && nss != 2 {
        return Grade::Unknown;
    }
    if nss == 1 {
        return Grade::Low("streams");
    }
    let (Some(ht), Some(htcap)) = (get(low, 3), get(low, 4)) else {
        return Grade::Unknown;
    };
    if ht.len() != 16 || htcap.len() != 2 {
        return Grade::Unknown;
    }
    if nss == 2 && cap[0] & 32 != 0 && ht[0] == 255 && ht[1] == 255 && htcap[0] & 0x42 == 0x42 {
        Grade::Ac
    } else {
        Grade::Low("phy")
    }
}

fn hex_id(file: &Path) -> Option<u16> {
    let s = fs::read_to_string(file).ok()?;
    let s = s.trim();
    if s.len() != 4 || !s.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    u16::from_str_radix(s, 16).ok()
}
fn usb_id(path: &Path) -> Option<(u16, u16)> {
    Some((
        hex_id(&path.join("idVendor"))?,
        hex_id(&path.join("idProduct"))?,
    ))
}

// USB descriptors can identify a candidate even before a WLAN binds. Keep
// these hints outside Device so they cannot be graded or used to select an AP.
#[derive(PartialEq, Eq, PartialOrd, Ord)]
struct Unbound {
    vid: u16,
    pid: u16,
    family: &'static str,
}
impl Unbound {
    fn report(&self) -> String {
        format!(
            "vid={:04x} usbpid={:04x} family={} warn=no_wlan",
            self.vid, self.pid, self.family
        )
    }
}

fn unbound(root: &Path) -> Vec<Unbound> {
    let Ok(entries) = fs::read_dir(root) else {
        return Vec::new();
    };
    let mut hints = Vec::new();
    for node in entries.flatten().take(128) {
        let name = node.file_name();
        let Some(name) = name.to_str() else { continue };
        if !name.contains('-')
            || !name
                .bytes()
                .all(|c| c.is_ascii_digit() || matches!(c, b'-' | b'.'))
        {
            continue;
        }
        // A hub, phone and dongle can successively occupy the same USB port.
        // Do not mix descriptors across hotplug, bind a driver, or claim a port.
        let path = node.path();
        let Ok(before) = fs::metadata(&path) else { continue };
        let Some(id @ (vid, pid)) = usb_id(&path) else { continue };
        let Some(family) = family::by_id(id) else { continue };
        if fs::read_to_string(path.join("bDeviceClass")).is_ok_and(|s| s.trim() == "09") {
            continue;
        }
        if fs::metadata(&path).is_ok_and(|m| (m.dev(), m.ino()) == (before.dev(), before.ino())) {
            hints.push(Unbound { vid, pid, family });
        }
    }
    hints.sort_unstable();
    hints.truncate(4);
    hints
}

pub(super) fn pending(root: &Path) -> String {
    unbound(root)
        .into_iter()
        .map(|dev| {
            format!(
                "out=USB {:04X}:{:04X} · {} 계열 후보 · WLAN 미생성\n",
                dev.vid,
                dev.pid,
                dev.family.to_ascii_uppercase()
            )
        })
        .collect()
}
fn interface(name: &str) -> Option<&str> {
    if name.starts_with("wlx") {
        return Some("wlx");
    }
    super::link::wireless(name).then_some(name)
}

#[derive(PartialEq, Eq, Debug)]
struct Device {
    net: String,
    ifindex: u32,
    phy: Option<u32>,
    usb: bool,
    // Volatile sysfs identity for alias grouping. It is never logged or exported.
    physical: Option<u64>,
    id: Option<(u16, u16)>,
    driver: String,
}
impl Device {
    fn read(net: &Path) -> Option<Self> {
        let name = net.file_name()?.to_str()?;
        let label = interface(name).or_else(|| {
            (net.join("phy80211").exists() && !name.starts_with("p2p")).then_some("other")
        })?;
        let phy = fs::read_to_string(net.join("phy80211/index"))
            .ok()
            .and_then(|s| s.trim().parse().ok());
        let dev = fs::canonicalize(net.join("device")).ok()?;
        let usb = dev.ancestors().any(|p| {
            p.file_name().and_then(|v| v.to_str()).is_some_and(|s| {
                s.strip_prefix("usb")
                    .is_some_and(|n| n.parse::<u32>().is_ok())
            })
        });
        if !usb && (name != "wlan0" || dev.components().any(|c| c.as_os_str() == "virtual")) {
            return None;
        }
        // Climb only to the first USB device, never identify an upstream hub as the radio.
        let physical = if usb {
            dev.ancestors()
                .take(2)
                .find(|p| p.join("idVendor").exists() || p.join("idProduct").exists())
        } else {
            None
        };
        let id = physical.and_then(usb_id);
        let physical = physical.and_then(|p| fs::metadata(p).ok().map(|m| m.ino()));
        let driver = fs::read_link(dev.join("driver")).ok();
        let driver = driver
            .as_ref()
            .and_then(|p| p.file_name()?.to_str())
            .filter(|s| {
                s.len() <= 32
                    && s.bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
            })
            .unwrap_or("unknown");
        let ifindex = fs::read_to_string(net.join("ifindex"))
            .ok()?
            .trim()
            .parse()
            .ok()?;
        Some(Self {
            net: label.into(),
            ifindex,
            phy,
            usb,
            physical,
            id,
            driver: driver.into(),
        })
    }
    fn family(&self) -> &'static str {
        if !self.usb {
            return "unknown";
        }
        match (
            self.id.and_then(family::by_id),
            family::by_driver(&self.driver),
        ) {
            (Some(id), Some(driver)) if id != driver => "unknown",
            (Some(name), _) | (_, Some(name)) => name,
            _ => "unknown",
        }
    }

    fn probe(&self) -> Grade {
        self.phy
            .and_then(|idx| super::netlink_ap::wiphy(idx).map(|reply| grade(idx, &reply)))
            .unwrap_or(Grade::Unknown)
    }

    // An ID can establish a known limitation. It cannot establish high performance.
    fn assessment(&self, measured: Grade) -> (Grade, &'static str) {
        match measured {
            _ if !self.usb => (Grade::Unknown, "none"),
            Grade::Unknown if self.id.and_then(family::by_id).is_some() => match self.family() {
                "rtl8821cu" | "rtl8851bu" | "rtl8811au" => (Grade::Low("streams"), "id"),
                "rtl8188eu" => (Grade::Low("dual"), "id"),
                "ath9k_htc" => (Grade::Low("phy"), "id"),
                _ => (Grade::Unknown, "unknown"),
            },
            Grade::Unknown => (Grade::Unknown, "unknown"),
            _ => (measured, "phy"),
        }
    }

    fn report(&self, measured: Grade) -> String {
        let id = self.id.map_or_else(
            || "vid=- usbpid=-".to_string(),
            |(v, p)| format!("vid={v:04x} usbpid={p:04x}"),
        );
        let chip = self.family();
        let (grade, basis) = self.assessment(measured);
        let (bus, status) = if self.usb {
            ("usb", grade.status())
        } else {
            ("nonusb", "class=na warn=none")
        };
        format!(
            "if={} bus={bus} {id} driver={} family={chip} basis={basis} {status}",
            self.net, self.driver
        )
    }

    fn display(&self, measured: Grade) -> String {
        let (grade, _) = self.assessment(measured);
        let family = match self.family() {
            "unknown" => "칩셋 계열 미확인".to_owned(),
            name => format!("{} 계열", name.to_ascii_uppercase()),
        };
        let id = self.id.map_or_else(
            || "ID 미확인".to_owned(),
            |(v, p)| format!("{v:04X}:{p:04X}"),
        );
        let driver = if self.driver == "unknown" {
            "미확인"
        } else {
            self.driver.as_str()
        };
        format!(
            "out={}\nout={family} · {}\nout=USB {id} · 드라이버 {driver}\n",
            grade.summary(),
            self.net
        )
    }
}

fn devices(net: &Path) -> std::io::Result<impl Iterator<Item = Device>> {
    let mut unique: Vec<Device> = Vec::new();
    for entry in fs::read_dir(net)?.take(128) {
        let Some(device) = Device::read(&entry?.path()) else {
            continue;
        };
        if let Some(prev) = unique.iter_mut().find(|d| {
            device.physical.is_some() && device.physical == d.physical && d.id == device.id
        }) {
            // Concurrent STA/AP drivers can expose wlan0 and rtwlan0 on one dongle.
            let rank = |d: &Device| (d.phy.is_none(), d.net != "wlan0", d.ifindex);
            if rank(&device) < rank(prev) {
                *prev = device;
            }
        } else {
            unique.push(device);
        }
    }
    unique.sort_unstable_by_key(|d| d.ifindex);
    Ok(unique.into_iter().take(4))
}

// A button press always inspects current interfaces. Never reuse a disconnected
// adapter from conn.txt or require a log session. out= preserves multiline results.
pub(super) fn diagnostic(net: &Path, ap_active: bool) -> String {
    let Ok(snapshot) = devices(net) else {
        return "out=무선 장치 정보를 읽지 못했습니다. 잠시 후 다시 확인하세요.\n".into();
    };
    let mut onboard = false;
    let mut usb = Vec::new();
    for device in snapshot {
        if device.usb {
            usb.push(device);
        } else {
            onboard = true;
        }
    }
    if usb.is_empty() {
        if onboard {
            return "out=차량 Wi-Fi 감지 · 외장 USB 동글 없음\n".into();
        }
        if ap_active {
            return "out=AP 사용 중 · USB 동글 정보 미확인\n".into();
        }
        return "out=USB Wi-Fi 동글이 감지되지 않았습니다.\nout=연결과 드라이버를 확인하고 동글을 다시 누르세요.\n".into();
    }
    usb.iter()
        .map(|d| d.display(d.probe()))
        .collect::<Vec<_>>()
        .join("out=\n")
}

#[derive(Default)]
pub(crate) struct Inventory {
    last: Vec<(Device, Grade)>,
    unbound: Vec<Unbound>,
}
impl Inventory {
    /// Consult USB IDs only while both the provider and the kernel see no WLAN.
    pub(crate) fn unbound_changes(
        &mut self,
        root: &Path,
        missing: bool,
        minute: bool,
    ) -> Vec<String> {
        if !missing {
            self.unbound.clear();
            return Vec::new();
        }
        let hints = unbound(root);
        if !minute && hints == self.unbound {
            return Vec::new();
        }
        let mut rows: Vec<_> = hints.iter().map(Unbound::report).collect();
        if rows.is_empty() && !self.unbound.is_empty() {
            rows.push("cleared=1".into());
        }
        self.unbound = hints;
        rows
    }

    // Off the reader thread. Only query a changed device, retry missing caps once a minute.
    pub(crate) fn changes(&mut self, net: &Path, tick: u32) -> Vec<String> {
        let Ok(entries) = devices(net) else {
            return Vec::new();
        };
        let mut current = Vec::new();
        let mut lines = Vec::new();
        for device in entries {
            let before = self
                .last
                .iter()
                .find(|(old, _)| old == &device)
                .map(|(_, g)| *g);
            let mut value = before.unwrap_or(Grade::Unknown);
            if device.usb
                && value == Grade::Unknown
                && (before.is_none() || tick.is_multiple_of(12))
            {
                value = device.probe();
            }
            if before != Some(value) || tick.is_multiple_of(12) {
                lines.push(device.report(value));
            }
            current.push((device, value));
        }
        for (old, _) in &self.last {
            if !current.iter().any(|(new, _)| new == old) {
                lines.insert(0, format!("if={} removed=1", old.net));
            }
        }
        self.last = current;
        lines
    }
}
