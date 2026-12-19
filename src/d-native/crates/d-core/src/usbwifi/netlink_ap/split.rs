// SPDX-License-Identifier: GPL-3.0-or-later
//! One read-only, index-filtered nl80211 split wiphy report. Linux sends the
//! rates/HE attributes and channel records in separate NEW_WIPHY messages.
//! No station, network, MAC or wiphy name is retained.

use super::{align4, attribute, attributes, build_request, family, receive, send, CAP};
use std::{os::fd::AsRawFd, time::Instant};

const BUDGET_MS: i32 = 80;
const MAX_PACKETS: usize = 24;
const MAX_PARTS: usize = 256;
const GET_PROTOCOL_FEATURES: u8 = 95;
const PROTOCOL_FEATURES: u16 = 173;
const SPLIT_WIPHY_DUMP: u16 = 174;
const SEQ: u32 = 3;
const MULTI: u16 = 2;

fn next<'a>(data: &mut &'a [u8]) -> Option<(u16, &'a [u8])> {
    let (kind, body) = attribute(data)?;
    (kind & 0x4000 == 0).then_some((kind & 0x3fff, body))
}

fn push(out: &mut Vec<u8>, kind: u16, body: &[u8]) -> Option<()> {
    let n = 4 + body.len();
    if out.len() + align4(n) > CAP {
        return None;
    }
    out.extend_from_slice(&(n as u16).to_le_bytes());
    out.extend_from_slice(&kind.to_le_bytes());
    out.extend_from_slice(body);
    out.resize(align4(out.len()), 0);
    Some(())
}

fn supported(mut data: &[u8]) -> bool {
    let mut feature = None;
    while !data.is_empty() {
        let Some((kind, v)) = next(&mut data) else { return false };
        if kind == PROTOCOL_FEATURES {
            if feature.is_some() || v.len() != 4 {
                return false;
            }
            let Ok(bytes) = v.try_into() else {return false};
            feature = Some(u32::from_le_bytes(bytes));
        }
    }
    feature.is_some_and(|bits| bits & 1 != 0)
}

fn request(id: u16, pid: u32, index: u32) -> [u8; 32] {
    let (mut req, _) = build_request(id, SEQ, pid, 1, 1, &index.to_le_bytes());
    req[0..4].copy_from_slice(&32u32.to_le_bytes());
    req[6..8].copy_from_slice(&0x301u16.to_le_bytes()); // NLM_F_REQUEST | NLM_F_DUMP
    req[28..30].copy_from_slice(&4u16.to_le_bytes());
    req[30..32].copy_from_slice(&SPLIT_WIPHY_DUMP.to_le_bytes());
    req
}

#[derive(Default)]
struct Band {
    caps: Vec<u8>,
    frequencies: Vec<u8>,
    seen: u16,
}
impl Band {
    fn merge(&mut self, mut fields: &[u8]) -> Option<()> {
        while !fields.is_empty() {
            let (k, v) = next(&mut fields)?;
            match k {
                1 => {
                    // One nested list per channel, plus a possible empty end fragment.
                    if self.frequencies.len() + v.len() > CAP {
                        return None;
                    }
                    let mut entries = v;
                    while !entries.is_empty() {
                        let (_, entry) = next(&mut entries)?;
                        let mut fields = entry;
                        let mut freq = false;
                        while !fields.is_empty() {
                            let (attr, val) = next(&mut fields)?;
                            if attr == 1 {
                                if freq || val.len() != 4 {
                                    return None;
                                }
                                freq = true;
                            }
                        }
                        if !freq {
                            return None;
                        }
                    }
                    self.frequencies.extend_from_slice(v);
                }
                3 | 4 | 7 | 8 | 9 => {
                    if self.seen & (1 << k) != 0 {
                        return None;
                    }
                    self.seen |= 1 << k;
                    push(&mut self.caps, k, v)?;
                }
                _ => {}
            }
        }
        Some(())
    }
}

#[derive(Default)]
struct Report {
    parts: usize,
    generation: Option<u32>,
    modes: Vec<u8>,
    bands: [Band; 2],
}
impl Report {
    fn fragment(&mut self, index: u32, mut data: &[u8]) -> Option<()> {
        let (mut phy, mut generation) = (None, None);
        let mut has_bands = false;
        while !data.is_empty() {
            let (k, v) = next(&mut data)?;
            match k {
                1 | 46 => {
                    let value = u32::from_le_bytes(v.try_into().ok()?);
                    let target = if k == 1 { &mut phy } else { &mut generation };
                    if target.replace(value).is_some() {
                        return None;
                    }
                }
                32 => {
                    if !self.modes.is_empty() || v.is_empty() {
                        return None;
                    }
                    push(&mut self.modes, k, v)?;
                }
                22 => {
                    if has_bands {
                        return None;
                    }
                    has_bands = true;
                    let mut list = v;
                    while !list.is_empty() {
                        let (kind, band) = next(&mut list)?;
                        if let Some(s) = self.bands.get_mut(usize::from(kind)) {
                            s.merge(band)?
                        }
                    }
                }
                _ => {}
            }
        }
        if phy != Some(index) || generation.is_none() || self.generation.is_some() && self.generation != generation
        {
            return None;
        }
        self.generation = generation;
        Some(())
    }
    fn feed(&mut self, mut packet: &[u8], id: u16, pid: u32, index: u32) -> Option<bool> {
        while !packet.is_empty() {
            self.parts += 1;
            if self.parts > MAX_PARTS {
                return None;
            }
            let size = u32::from_le_bytes(*packet.first_chunk()?) as usize;
            let msg = packet.get(..size)?;
            packet = packet.get(align4(size)..)?;
            let (h, body) = msg.split_first_chunk::<16>()?;
            if h[6..8] != MULTI.to_le_bytes() || h[8..12] != SEQ.to_le_bytes()
                || h[12..] != pid.to_le_bytes() {
                return None;
            }
            if h[4..6] == 3u16.to_le_bytes() {
                // NLMSG_DONE. Reject interruption, trailing messages or non-zero errno.
                return (packet.is_empty() && (body.is_empty() || body == [0; 4])).then_some(true);
            }
            let [3, _, 0, 0, attrs @ ..] = body else {return None};
            if h[4..6] != id.to_le_bytes() {
                return None;
            }
            self.fragment(index, attrs)?;
        }
        Some(false)
    }
    fn finish(mut self, index: u32) -> Option<Vec<u8>> {
        // Missing bands can also mean an incomplete split response. The compact
        // request can still identify a single-band adapter on an older driver.
        if self.modes.is_empty() {
            return None;
        }
        let mut bands = Vec::new();
        for (k, b) in self.bands.iter_mut().enumerate() {
            if b.frequencies.is_empty() || b.seen == 0 {
                return None;
            }
            push(&mut b.caps, 1, &b.frequencies)?;
            push(&mut bands, k as u16, &b.caps)?;
        }
        let mut out = self.modes;
        push(&mut out, 1, &index.to_le_bytes())?;
        push(&mut out, 22, &bands)?;
        Some(out)
    }
}

fn left(start: Instant) -> Option<i32> {
    let elapsed = start.elapsed().as_millis();
    (elapsed < BUDGET_MS as u128).then(|| BUDGET_MS - elapsed as i32)
}
pub(super) fn read(index: u32, reply: &mut [u8; CAP]) -> Option<Vec<u8>> {
    let start = Instant::now();
    let (socket, id, pid) = family(reply, BUDGET_MS).ok()?;
    let fd = socket.as_raw_fd();
    // Guard old kernels that can ignore both the split flag and the wiphy filter.
    let (mut ask, _) = build_request(id, 2, pid, GET_PROTOCOL_FEATURES, 0, &[]);
    ask[..4].copy_from_slice(&20u32.to_le_bytes());
    send(fd, &ask[..20])?;
    let n = receive(fd, reply, left(start)?)?;
    if !supported(attributes(reply.get(..n)?, id, 2, pid, GET_PROTOCOL_FEATURES).ok()?) {
        return None;
    }
    send(fd, &request(id, pid, index))?;
    let mut report = Report::default();
    for _ in 0..MAX_PACKETS {
        let n = receive(fd, reply, left(start)?)?;
        if report.feed(&reply[..n], id, pid, index)? {
            return report.finish(index);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::super::tests::{genl_msg, nla};
    use super::*;
    const ID: u16 = 37;
    const PID: u32 = 122;
    const INDEX: u32 = 0;

    fn chunk(extra: &[u8]) -> Vec<u8> {
        let fields = [
            nla(1, &INDEX.to_le_bytes()),
            nla(46, &9u32.to_le_bytes()),
            extra.to_vec(),
        ]
        .concat();
        genl_msg(ID, MULTI, SEQ, PID, 3, &fields)
    }
    fn done() -> Vec<u8> {
        let mut v = genl_msg(3, MULTI, SEQ, PID, 0, &[]);
        v[17] = 0;
        v
    }
    fn he(width: u8) -> Vec<u8> {
        let mut phy = [0; 11];
        phy[0] = width;
        let entry = [nla(1, &nla(3, &[])), nla(3, &phy), nla(4, &[250, 255, 250, 255])].concat();
        nla(9, &nla(1, &entry))
    }
    fn channel(i: u16, mhz: u32) -> Vec<u8> {
        nla(i, &nla(1, &mhz.to_le_bytes()))
    }
    fn band(i: u16, p: &[u8]) -> Vec<u8> {
        chunk(&nla(22, &nla(i, p)))
    }

    #[test]
    fn request_requires_split_support_and_one_phy() {
        assert_eq!(
            request(ID, PID, 4),
            genl_msg(
                ID,
                0x301,
                SEQ,
                PID,
                1,
                &[nla(1, &4u32.to_le_bytes()), nla(174, &[])].concat()
            )
            .as_slice()
        );
        let features = nla(173, &[1, 0, 0, 0]);
        assert!(supported(&features));
        assert!(!supported(&nla(173, &[2, 0, 0, 0])));
        assert!(!supported(&[features.clone(), features.clone()].concat()));
        for end in 0..features.len() {
            assert!(!supported(&features[..end]));
        }
    }

    #[test]
    fn reassembles_he_across_datagrams_and_discards_private_fields() {
        let modes = nla(32, &nla(3, &[]));
        let a = [
            chunk(&nla(2, b"not-exported\0")),
            chunk(&modes),
            band(0, &he(2)),
            band(0, &nla(1, &channel(0, 2412))),
        ]
        .concat();
        let b = [
            band(0, &nla(1, &channel(1, 2417))),
            band(0, &nla(1, &[])),
            band(1, &he(4)),
            band(1, &nla(1, &channel(0, 5180))),
            chunk(&nla(22, &[])),
            done(),
        ]
        .concat();
        let mut report = Report::default();
        assert_eq!(report.feed(&a, ID, PID, INDEX), Some(false));
        assert_eq!(report.feed(&b, ID, PID, INDEX), Some(true));
        let low = [he(2), nla(1, &[channel(0, 2412), channel(1, 2417)].concat())].concat();
        let high = [he(4), nla(1, &channel(0, 5180))].concat();
        let expected = [
            modes,
            nla(1, &INDEX.to_le_bytes()),
            nla(22, &[nla(0, &low), nla(1, &high)].concat()),
        ]
        .concat();
        assert_eq!(report.finish(INDEX), Some(expected));
    }

    #[test]
    fn rejects_fragment_and_transport_mismatch() {
        let p = band(1, &he(4));
        for end in 1..p.len() {
            assert_eq!(Report::default().feed(&p[..end], ID, PID, INDEX), None);
        }
        for pos in [4, 6, 8, 12, 16, 18, 20, 24] {
            let mut invalid = p.clone();
            invalid[pos] ^= 16;
            assert_eq!(Report::default().feed(&invalid, ID, PID, INDEX), None);
        }
        let mut changed = chunk(&[]);
        changed[32] ^= 1;
        let mut failed = done();
        failed[16] = 1;
        for invalid in [
            p.clone(),
            changed,
            failed,
            [done(), chunk(&[])].concat(),
            band(1, &nla(1, &[0, 0, 0, 0])),
        ] {
            let mut report = Report::default();
            assert_eq!(report.feed(&p, ID, PID, INDEX), Some(false));
            assert_eq!(report.feed(&invalid, ID, PID, INDEX), None);
        }
    }

    #[test]
    fn incomplete_or_over_budget_cannot_supply_a_grade() {
        let mut incomplete = Report::default();
        assert_eq!(
            incomplete.feed(&[band(0, &he(2)), done()].concat(), ID, PID, INDEX),
            Some(true)
        );
        assert_eq!(incomplete.finish(INDEX), None);
        let mut report = Report::default();
        let p = chunk(&[]);
        for _ in 0..MAX_PARTS {
            assert_eq!(report.feed(&p, ID, PID, INDEX), Some(false));
        }
        assert_eq!(report.feed(&done(), ID, PID, INDEX), None);
        assert_eq!(
            left(Instant::now() - std::time::Duration::from_millis(BUDGET_MS as u64)),
            None
        );
        assert!(push(&mut Vec::new(), 1, &[0; CAP]).is_none());
    }
}
