// SPDX-License-Identifier: GPL-3.0-or-later
//! Read-only Generic Netlink (`nl80211`) AP state probe emitting fixed 64-byte `LNAP` v1 frames.
//! Never writes to stderr and always writes a 64-byte binary frame to stdout (fd 1).

use crate::climate::platform::PollFd;
mod split;
use std::{
    ffi::OsString,
    os::{
        fd::{AsRawFd, FromRawFd, OwnedFd},
        unix::ffi::OsStrExt,
    },
};

pub(crate) const OK: u8 = 0;
pub(crate) const UNSUPPORTED: u8 = 1;
pub(crate) const NOT_READY: u8 = 2;
pub(crate) const INVALID: u8 = 3;

const CAP: usize = 8192;
const AF_NETLINK: i32 = 16;
const SOCK_RAW: i32 = 3;
const SOCK_NONBLOCK: i32 = 0o4000;
const SOCK_CLOEXEC: i32 = 0o2000000;
const NETLINK_GENERIC: i32 = 16;
const POLLIN: i16 = 1;
const MSG_TRUNC: i32 = 0x20;
const MSG_DONTWAIT: i32 = 0x40;

#[repr(C)]
struct SockAddrNl {
    family: u16,
    pad: u16,
    pid: u32,
    groups: u32,
}

unsafe extern "C" {
    fn socket(domain: i32, ty: i32, protocol: i32) -> i32;
    fn bind(fd: i32, addr: *const core::ffi::c_void, len: u32) -> i32;
    fn getsockname(fd: i32, addr: *mut SockAddrNl, len: *mut u32) -> i32;
    fn sendto(
        fd: i32,
        buf: *const u8,
        len: usize,
        flags: i32,
        addr: *const SockAddrNl,
        addrlen: u32,
    ) -> isize;
    fn recvfrom(
        fd: i32,
        buf: *mut u8,
        len: usize,
        flags: i32,
        addr: *mut SockAddrNl,
        addrlen: *mut u32,
    ) -> isize;
    fn poll(fds: *mut PollFd, nfds: usize, timeout: i32) -> i32;
}

const fn align4(n: usize) -> usize {
    (n + 3) & !3
}

pub(crate) fn result_frame(status: u8) -> [u8; 64] {
    let mut out = [0u8; 64];
    out[0..4].copy_from_slice(b"LNAP");
    out[4] = 1;
    out[5] = status;
    out[7] = 64;
    out
}

pub(crate) fn parse_ifindex(p: &[u8]) -> Option<u32> {
    if p.first()? == &b'0' || p.len() > 9 {
        return None;
    }
    let mut n = 0u32;
    for &b in p {
        if !b.is_ascii_digit() {
            return None;
        }
        n = n * 10 + u32::from(b - b'0');
    }
    (n > 0).then_some(n)
}

/// Validate the entire netlink envelope before exposing any attributes.
/// The version byte at offset 17 is deliberately ignored, as on older kernels.
fn attributes(p: &[u8], msg_type: u16, seq: u32, pid: u32, command: u8) -> Result<&[u8], u8> {
    let (h, payload) = p.split_first_chunk::<20>().ok_or(INVALID)?;
    if h[..4] != u32::try_from(p.len()).map_err(|_| INVALID)?.to_le_bytes()
        || h[6..8] != [0, 0]
        || h[8..12] != seq.to_le_bytes()
        || h[12..16] != pid.to_le_bytes()
    {
        return Err(INVALID);
    }
    if h[4..6] == msg_type.to_le_bytes() && p.len() <= CAP && h[16] == command && h[18..] == [0, 0]
    {
        return Ok(payload);
    }
    // NLMSG_ERROR contains a nonzero errno and the original 16-byte request header.
    if p.len() >= 36 && h[4..6] == 2u16.to_le_bytes() && h[16..20] != [0; 4] {
        return Err(UNSUPPORTED);
    }
    Err(INVALID)
}

/// Return the exact unpadded value and keep the raw type flags. The compact
/// reply rejects flagged versions of known fields. Split replies additionally
/// support nested data. Never advance the cursor after a malformed attribute.
fn attribute<'a>(input: &mut &'a [u8]) -> Option<(u16, &'a [u8])> {
    let [lo, hi, kind, flags] = *input.first_chunk::<4>()?;
    let size = usize::from(u16::from_le_bytes([lo, hi]));
    let value = input.get(4..size)?;
    *input = input.get(align4(size)..)?;
    Some((u16::from_le_bytes([kind, flags]), value))
}

pub(crate) fn parse_family(p: &[u8], seq: u32, pid: u32) -> Result<u16, u8> {
    let mut fields = attributes(p, 16, seq, pid, 1)?;
    let mut id = None;
    let mut named = false;
    while !fields.is_empty() {
        let (kind, value) = attribute(&mut fields).ok_or(INVALID)?;
        match kind {
            1 if id.is_none() => {
                id = Some(u16::from_le_bytes(value.try_into().map_err(|_| INVALID)?))
            }
            2 if !named && value == b"nl80211\0" => named = true,
            _ if matches!(kind & 0x3fff, 1 | 2) => return Err(INVALID),
            _ => {}
        }
    }
    id.filter(|&family| named && family > 16).ok_or(UNSUPPORTED)
}

pub(crate) fn parse_interface_reply(
    p: &[u8],
    msg_type: u16,
    seq: u32,
    pid: u32,
    wanted: u32,
) -> [u8; 64] {
    interface(p, msg_type, seq, pid, wanted).unwrap_or_else(result_frame)
}

fn interface(p: &[u8], msg_type: u16, seq: u32, pid: u32, wanted: u32) -> Result<[u8; 64], u8> {
    let mut fields = attributes(p, msg_type, seq, pid, 7)?;
    let (mut index, mut iftype, mut freq) = (0u32, 0u32, 0u32);
    let mut mask = 0u8;
    let mut mac = [0u8; 6];
    let mut ssid = &[][..];
    while !fields.is_empty() {
        let (kind, value) = attribute(&mut fields).ok_or(INVALID)?;
        let number = || {
            value
                .try_into()
                .map(u32::from_le_bytes)
                .map_err(|_| INVALID)
        };
        let bit = match kind {
            3 => {
                index = number()?;
                1
            }
            5 => {
                iftype = number()?;
                2
            }
            6 => {
                mac = value.try_into().map_err(|_| INVALID)?;
                4
            }
            38 => {
                freq = number()?;
                8
            }
            52 if (1..=32).contains(&value.len()) => {
                ssid = value;
                16
            }
            _ if matches!(kind & 0x3fff, 3 | 5 | 6 | 38 | 52) => return Err(INVALID),
            _ => continue,
        };
        if mask & bit != 0 {
            return Err(INVALID);
        }
        mask |= bit;
    }
    if mask & 3 != 3 {
        return Err(UNSUPPORTED);
    }
    if index != wanted || wanted == 0 {
        return Err(INVALID);
    }
    if iftype != 3 {
        return Err(NOT_READY);
    }
    if mask != 31 {
        return Err(UNSUPPORTED);
    }
    if !(1..=100_000).contains(&freq) || mac[0] & 1 != 0 || mac == [0; 6] {
        return Err(INVALID);
    }
    let mut out = result_frame(OK);
    out[8..12].copy_from_slice(&index.to_be_bytes());
    out[12..16].copy_from_slice(&iftype.to_be_bytes());
    out[16..20].copy_from_slice(&freq.to_be_bytes());
    out[20] = ssid.len() as u8;
    out[22..28].copy_from_slice(&mac);
    out.get_mut(28..28 + ssid.len())
        .ok_or(INVALID)?
        .copy_from_slice(ssid);
    Ok(out)
}

fn build_request<const N: usize>(
    msg_type: u16,
    seq: u32,
    pid: u32,
    command: u8,
    attr: u16,
    value: &[u8; N],
) -> ([u8; 32], usize) {
    // Only constant 0/4/8-byte query payloads are constructed here.
    const {
        assert!(N <= 8);
    }
    let length = N;
    let size = 20 + align4(length + 4);
    let mut p = [0u8; 32];
    p[0..4].copy_from_slice(&(size as u32).to_le_bytes());
    p[4..6].copy_from_slice(&msg_type.to_le_bytes());
    p[6..8].copy_from_slice(&1u16.to_le_bytes());
    p[8..12].copy_from_slice(&seq.to_le_bytes());
    p[12..16].copy_from_slice(&pid.to_le_bytes());
    p[16] = command;
    p[17] = 1;
    p[20..22].copy_from_slice(&((length + 4) as u16).to_le_bytes());
    p[22..24].copy_from_slice(&attr.to_le_bytes());
    p[24..24 + length].copy_from_slice(value);
    (p, size)
}

fn send(fd: i32, req: &[u8]) -> Option<()> {
    let kernel = SockAddrNl {
        family: AF_NETLINK as u16,
        pad: 0,
        pid: 0,
        groups: 0,
    };
    let addr_len = std::mem::size_of::<SockAddrNl>() as u32;
    // SAFETY: the read-only request slice and the initialized sockaddr_nl outlive sendto.
    let sent = unsafe { sendto(fd, req.as_ptr(), req.len(), 0, &kernel, addr_len) };
    (sent == req.len() as isize).then_some(())
}

fn receive(fd: i32, reply: &mut [u8; CAP], timeout: i32) -> Option<usize> {
    let addr_len = std::mem::size_of::<SockAddrNl>() as u32;
    let mut pfd = PollFd::new(fd, POLLIN);
    // SAFETY: exactly one initialized repr(C) pollfd is writable by poll.
    if unsafe { poll(&mut pfd, 1, timeout) } != 1 || pfd.revents != POLLIN {
        return None;
    }
    let mut peer = SockAddrNl {
        family: 0,
        pad: 0,
        pid: u32::MAX,
        groups: u32::MAX,
    };
    let mut plen = addr_len;
    // SAFETY: reply has CAP bytes. plen initially covers peer, and both
    // kernel-reported lengths are validated before any bytes are parsed.
    let n = unsafe {
        recvfrom(
            fd,
            reply.as_mut_ptr(),
            CAP,
            MSG_TRUNC | MSG_DONTWAIT,
            &mut peer,
            &mut plen,
        )
    };
    if n <= 0
        || (n as usize) > CAP
        || plen != addr_len
        || peer.family != AF_NETLINK as u16
        || peer.pid != 0
        || peer.groups != 0
    {
        return None;
    }
    Some(n as usize)
}

// Share the verified peer/sequence checks with the read-only radio inventory.
fn family(reply: &mut [u8; CAP], timeout: i32) -> Result<(OwnedFd, u16, u32), u8> {
    // SAFETY: socket uses scalar protocol constants and returns a new descriptor.
    let raw_fd = unsafe {
        socket(
            AF_NETLINK,
            SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK,
            NETLINK_GENERIC,
        )
    };
    if raw_fd < 0 {
        return Err(UNSUPPORTED);
    }
    // SAFETY: successful socket returned a nonnegative fd owned solely here.
    let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
    let addr_len = std::mem::size_of::<SockAddrNl>() as u32;
    let mut local = SockAddrNl {
        family: AF_NETLINK as u16,
        pad: 0,
        pid: 0,
        groups: 0,
    };
    let mut slen = addr_len;
    // SAFETY: local has the kernel sockaddr_nl layout and length. On successful
    // bind the same storage and an initialized length are available for getsockname.
    let identified = unsafe {
        bind(
            fd.as_raw_fd(),
            (&raw const local).cast::<core::ffi::c_void>(),
            addr_len,
        ) >= 0
            && getsockname(fd.as_raw_fd(), &mut local, &mut slen) >= 0
    };
    if !identified
        || slen != addr_len
        || local.family != AF_NETLINK as u16
        || local.groups != 0
        || local.pid == 0
    {
        return Err(UNSUPPORTED);
    }
    let pid = local.pid;
    let (req1, len1) = build_request(16, 1, pid, 3, 2, b"nl80211\0");
    send(fd.as_raw_fd(), req1.get(..len1).ok_or(UNSUPPORTED)?).ok_or(UNSUPPORTED)?;
    let n1 = receive(fd.as_raw_fd(), reply, timeout).ok_or(UNSUPPORTED)?;
    let family_id = parse_family(&reply[..n1], 1, pid)?;
    Ok((fd, family_id, pid))
}

fn query(
    wanted: u32,
    command: u8,
    attr: u16,
    reply: &mut [u8; CAP],
    timeout: i32,
) -> Result<(usize, u16, u32), u8> {
    let (fd, family_id, pid) = family(reply, timeout)?;
    let wanted_le = wanted.to_le_bytes();
    let (req2, len2) = build_request(family_id, 2, pid, command, attr, &wanted_le);
    send(fd.as_raw_fd(), req2.get(..len2).ok_or(NOT_READY)?).ok_or(NOT_READY)?;
    let n2 = receive(fd.as_raw_fd(), reply, timeout).ok_or(NOT_READY)?;
    Ok((n2, family_id, pid))
}

// HE per-interface capabilities require a split report. Retry old kernels on a
// fresh socket so late multipart messages cannot contaminate the compact reply.
pub(super) fn wiphy(index: u32) -> Option<Vec<u8>> {
    if index > i32::MAX as u32 {
        return None;
    } // -1 means no wiphy filter
    let mut reply = [0u8; CAP];
    if let Some(report) = split::read(index, &mut reply) {
        return Some(report);
    }
    let (n, family_id, pid) = query(index, 1, 1, &mut reply, 40).ok()?;
    Some(
        attributes(reply.get(..n)?, family_id, 2, pid, 3)
            .ok()?
            .to_vec(),
    )
}

fn probe_kernel(wanted: u32) -> [u8; 64] {
    let mut reply = [0u8; CAP];
    let (n2, family_id, pid) = match query(wanted, 5, 3, &mut reply, 250) {
        Ok(result) => result,
        Err(status) => return result_frame(status),
    };
    parse_interface_reply(&reply[..n2], family_id, 2, pid, wanted)
}

pub(crate) fn probe_os_args(args: &[OsString]) -> [u8; 64] {
    let [arg] = args else {
        return result_frame(INVALID);
    };
    let Some(wanted) = parse_ifindex(arg.as_bytes()) else {
        return result_frame(INVALID);
    };
    probe_kernel(wanted)
}

pub(crate) fn run_os(args: &[OsString]) -> i32 {
    let out = probe_os_args(args);
    use std::io::Write;
    let mut stdout = std::io::stdout().lock();
    i32::from(stdout.write_all(&out).and_then(|_| stdout.flush()).is_err())
}

#[cfg(test)]
mod tests {
    use super::*;

    pub(super) fn nla(kind: u16, payload: &[u8]) -> Vec<u8> {
        let n = (4 + payload.len()) as u16;
        let pad = align4(usize::from(n));
        let mut buf = vec![0u8; pad];
        buf[0..2].copy_from_slice(&n.to_le_bytes());
        buf[2..4].copy_from_slice(&kind.to_le_bytes());
        buf[4..4 + payload.len()].copy_from_slice(payload);
        buf
    }

    pub(super) fn genl_msg(
        msg_type: u16,
        flags: u16,
        seq: u32,
        pid: u32,
        cmd: u8,
        attrs: &[u8],
    ) -> Vec<u8> {
        let total = 20 + attrs.len();
        let mut buf = vec![0u8; total];
        buf[0..4].copy_from_slice(&(total as u32).to_le_bytes());
        buf[4..6].copy_from_slice(&msg_type.to_le_bytes());
        buf[6..8].copy_from_slice(&flags.to_le_bytes());
        buf[8..12].copy_from_slice(&seq.to_le_bytes());
        buf[12..16].copy_from_slice(&pid.to_le_bytes());
        buf[16] = cmd;
        buf[17] = 1;
        buf[20..].copy_from_slice(attrs);
        buf
    }

    #[test]
    fn ifindex_grammar_matches_ap_probe_c() {
        assert_eq!(parse_ifindex(b""), None);
        assert_eq!(parse_ifindex(b"0"), None);
        assert_eq!(parse_ifindex(b"07"), None);
        assert_eq!(parse_ifindex(b"-1"), None);
        assert_eq!(parse_ifindex(b"1000000000"), None);
        assert_eq!(parse_ifindex(b"1"), Some(1));
        assert_eq!(parse_ifindex(b"999999999"), Some(999_999_999));
    }

    #[test]
    fn bad_cli_args_emit_64_byte_invalid_frame_without_hitting_kernel() {
        for bad in [
            vec![],
            vec![OsString::from("0")],
            vec![OsString::from("1"), OsString::from("2")],
            vec![OsString::from("wlan0")],
        ] {
            let frame = probe_os_args(&bad);
            assert_eq!(&frame[0..8], &[b'L', b'N', b'A', b'P', 1, INVALID, 0, 64]);
            assert_eq!(&frame[8..64], &[0u8; 56]);
        }
    }

    #[test]
    fn malformed_attributes_never_advance_or_publish_partial_fields() {
        let mut raw = [0u8; 12];
        raw[2] = 3;
        for length in 0..=u16::MAX {
            raw[..2].copy_from_slice(&length.to_le_bytes());
            let mut rest = raw.as_slice();
            let parsed = attribute(&mut rest);
            if (4..=12).contains(&length) {
                assert_eq!(parsed, Some((3, &raw[4..usize::from(length)])));
                assert_eq!(rest.len(), raw.len() - align4(length.into()));
            } else {
                assert_eq!(parsed, None);
                assert_eq!(rest, raw);
            }
        }
        // A partial header, missing alignment padding and a second ifindex
        // must all invalidate the whole reply, even after correct fields.
        let good = nla(3, &7u32.to_le_bytes());
        for tail in [&[1, 2, 3][..], &[5, 0, 52, 0, b'x'], &good] {
            let packet = genl_msg(27, 0, 2, 77, 7, &[good.as_slice(), tail].concat());
            assert_eq!(
                parse_interface_reply(&packet, 27, 2, 77, 7),
                result_frame(INVALID)
            );
        }
    }

    #[test]
    fn family_and_interface_replies_match_lnap_v1_contract() {
        let mut fam_attrs = Vec::new();
        fam_attrs.extend_from_slice(&nla(1, &27u16.to_le_bytes()));
        fam_attrs.extend_from_slice(&nla(2, b"nl80211\0"));
        let fam = genl_msg(16, 0, 1, 4242, 1, &fam_attrs);
        assert_eq!(parse_family(&fam, 1, 4242), Ok(27));

        let mut iface_attrs = Vec::new();
        iface_attrs.extend_from_slice(&nla(3, &7u32.to_le_bytes()));
        iface_attrs.extend_from_slice(&nla(5, &3u32.to_le_bytes()));
        iface_attrs.extend_from_slice(&nla(6, &[0x02, 0x11, 0x22, 0x33, 0x44, 0x55]));
        iface_attrs.extend_from_slice(&nla(38, &5220u32.to_le_bytes()));
        iface_attrs.extend_from_slice(&nla(52, b"DanpungAP"));
        let iface = genl_msg(27, 0, 2, 4242, 7, &iface_attrs);
        let out = parse_interface_reply(&iface, 27, 2, 4242, 7);
        assert_eq!(&out[0..8], &[b'L', b'N', b'A', b'P', 1, OK, 0, 64]);
        assert_eq!(u32::from_be_bytes([out[8], out[9], out[10], out[11]]), 7);
        assert_eq!(u32::from_be_bytes([out[12], out[13], out[14], out[15]]), 3);
        assert_eq!(
            u32::from_be_bytes([out[16], out[17], out[18], out[19]]),
            5220
        );
        assert_eq!(out[20], 9);
        assert_eq!(out[21], 0);
        assert_eq!(&out[22..28], &[0x02, 0x11, 0x22, 0x33, 0x44, 0x55]);
        assert_eq!(&out[28..37], b"DanpungAP");
        assert_eq!(&out[37..64], &[0u8; 27]);

        // Non-AP interface mode (STA = 2) yields NOT_READY (2) with zeroed tail.
        let mut sta_attrs = Vec::new();
        sta_attrs.extend_from_slice(&nla(3, &7u32.to_le_bytes()));
        sta_attrs.extend_from_slice(&nla(5, &2u32.to_le_bytes()));
        let sta = genl_msg(27, 0, 2, 4242, 7, &sta_attrs);
        let sta_out = parse_interface_reply(&sta, 27, 2, 4242, 7);
        assert_eq!(
            &sta_out[0..8],
            &[b'L', b'N', b'A', b'P', 1, NOT_READY, 0, 64]
        );
        assert_eq!(&sta_out[8..64], &[0u8; 56]);

        // Flagged scalar attribute (NLA_F_NESTED = 0x8000 | 3) is rejected as INVALID (3).
        let mut bad_attrs = Vec::new();
        bad_attrs.extend_from_slice(&nla(0x8003, &7u32.to_le_bytes()));
        let bad = genl_msg(27, 0, 2, 4242, 7, &bad_attrs);
        let bad_out = parse_interface_reply(&bad, 27, 2, 4242, 7);
        assert_eq!(bad_out[5], INVALID);

        // NLMSG_ERROR with non-zero errno yields UNSUPPORTED (1).
        let mut err_msg = vec![0u8; 36];
        err_msg[0..4].copy_from_slice(&36u32.to_le_bytes());
        err_msg[4..6].copy_from_slice(&2u16.to_le_bytes());
        err_msg[8..12].copy_from_slice(&1u32.to_le_bytes());
        err_msg[12..16].copy_from_slice(&4242u32.to_le_bytes());
        err_msg[16..20].copy_from_slice(&(-2i32).to_le_bytes());
        assert_eq!(parse_family(&err_msg, 1, 4242), Err(UNSUPPORTED));
    }
}
