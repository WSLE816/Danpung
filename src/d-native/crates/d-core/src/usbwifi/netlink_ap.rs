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
    fn write(fd: i32, buf: *const u8, count: usize) -> isize;
}

fn le16(p: &[u8]) -> u16 {
    u16::from_le_bytes([p[0], p[1]])
}

fn le32(p: &[u8]) -> u32 {
    u32::from_le_bytes([p[0], p[1], p[2], p[3]])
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
    if p.is_empty() || p[0] == b'0' || p.len() > 9 {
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

fn header(p: &[u8], msg_type: u16, seq: u32, pid: u32, command: u8) -> u8 {
    let size = p.len();
    if !(20..=CAP).contains(&size)
        || le32(&p[0..4]) != size as u32
        || le16(&p[4..6]) != msg_type
        || le16(&p[6..8]) != 0
        || le32(&p[8..12]) != seq
        || le32(&p[12..16]) != pid
        || p[16] != command
        || p[18] != 0
        || p[19] != 0
    {
        return INVALID;
    }
    OK
}

fn error_reply(p: &[u8], seq: u32, pid: u32) -> u8 {
    let size = p.len();
    if size >= 36
        && le32(&p[0..4]) == size as u32
        && le16(&p[4..6]) == 2
        && le16(&p[6..8]) == 0
        && le32(&p[8..12]) == seq
        && le32(&p[12..16]) == pid
        && le32(&p[16..20]) != 0
    {
        UNSUPPORTED
    } else {
        INVALID
    }
}

pub(crate) fn parse_family(p: &[u8], seq: u32, pid: u32) -> Result<u16, u8> {
    if header(p, 16, seq, pid, 1) != OK {
        return Err(error_reply(p, seq, pid));
    }
    let mut at = 20usize;
    let mut seen = 0u32;
    let mut name = 0u32;
    let mut id = 0u16;
    while at < p.len() {
        if p.len() - at < 4 {
            return Err(INVALID);
        }
        let n = usize::from(le16(&p[at..at + 2]));
        let kind = le16(&p[at + 2..at + 4]);
        let pad = align4(n);
        if n < 4 || pad > p.len() - at {
            return Err(INVALID);
        }
        if kind == 1 {
            if seen != 0 || n != 6 {
                return Err(INVALID);
            }
            seen += 1;
            id = le16(&p[at + 4..at + 6]);
        } else if kind == 2 {
            if name != 0 || n != 12 || &p[at + 4..at + 12] != b"nl80211\0" {
                return Err(INVALID);
            }
            name += 1;
        } else if (kind & 0x3fff) == 1 || (kind & 0x3fff) == 2 {
            return Err(INVALID);
        }
        at += pad;
    }
    if seen == 1 && name == 1 && id > 16 {
        Ok(id)
    } else {
        Err(UNSUPPORTED)
    }
}

pub(crate) fn parse_interface_reply(
    p: &[u8],
    msg_type: u16,
    seq: u32,
    pid: u32,
    wanted: u32,
) -> [u8; 64] {
    if header(p, msg_type, seq, pid, 7) != OK {
        return result_frame(error_reply(p, seq, pid));
    }
    let mut at = 20usize;
    let mut index = 0u32;
    let mut iftype = 0u32;
    let mut freq = 0u32;
    let mut mask = 0u32;
    let mut ssidlen = 0usize;
    let mut mac = [0u8; 6];
    let mut ssid = [0u8; 32];
    while at < p.len() {
        if p.len() - at < 4 {
            return result_frame(INVALID);
        }
        let n = usize::from(le16(&p[at..at + 2]));
        let kind = le16(&p[at + 2..at + 4]);
        let pad = align4(n);
        if n < 4 || pad > p.len() - at {
            return result_frame(INVALID);
        }
        let v = &p[at + 4..at + n];
        let bit = match kind {
            3 => {
                if n != 8 {
                    return result_frame(INVALID);
                }
                index = le32(v);
                1
            }
            5 => {
                if n != 8 {
                    return result_frame(INVALID);
                }
                iftype = le32(v);
                2
            }
            6 => {
                if n != 10 {
                    return result_frame(INVALID);
                }
                mac.copy_from_slice(v);
                4
            }
            38 => {
                if n != 8 {
                    return result_frame(INVALID);
                }
                freq = le32(v);
                8
            }
            52 => {
                if !(5..=36).contains(&n) {
                    return result_frame(INVALID);
                }
                ssidlen = n - 4;
                ssid[..ssidlen].copy_from_slice(v);
                16
            }
            _ => {
                if matches!(kind & 0x3fff, 3 | 5 | 6 | 38 | 52) {
                    return result_frame(INVALID);
                }
                0
            }
        };
        if bit != 0 && (mask & bit) != 0 {
            return result_frame(INVALID);
        }
        mask |= bit;
        at += pad;
    }
    if (mask & 3) != 3 {
        return result_frame(UNSUPPORTED);
    }
    if index != wanted || wanted == 0 {
        return result_frame(INVALID);
    }
    if iftype != 3 {
        return result_frame(NOT_READY);
    }
    if mask != 31 {
        return result_frame(UNSUPPORTED);
    }
    if freq == 0 || freq > 100_000 || (mac[0] & 1) != 0 || mac == [0u8; 6] {
        return result_frame(INVALID);
    }
    let mut out = result_frame(OK);
    out[8..12].copy_from_slice(&index.to_be_bytes());
    out[12..16].copy_from_slice(&iftype.to_be_bytes());
    out[16..20].copy_from_slice(&freq.to_be_bytes());
    out[20] = ssidlen as u8;
    out[22..28].copy_from_slice(&mac);
    out[28..28 + ssidlen].copy_from_slice(&ssid[..ssidlen]);
    out
}

pub(crate) fn build_request(
    msg_type: u16,
    seq: u32,
    pid: u32,
    command: u8,
    attr: u16,
    value: &[u8],
) -> ([u8; 32], usize) {
    let length = value.len();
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
    let sent = unsafe { sendto(fd, req.as_ptr(), req.len(), 0, &kernel, addr_len) };
    (sent == req.len() as isize).then_some(())
}

fn receive(fd: i32, reply: &mut [u8; CAP], timeout: i32) -> Option<usize> {
    let addr_len = std::mem::size_of::<SockAddrNl>() as u32;
    let mut pfd = PollFd::new(fd, POLLIN);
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
    let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
    let addr_len = std::mem::size_of::<SockAddrNl>() as u32;
    let mut local = SockAddrNl {
        family: AF_NETLINK as u16,
        pad: 0,
        pid: 0,
        groups: 0,
    };
    let mut slen = addr_len;
    if unsafe {
        bind(
            fd.as_raw_fd(),
            (&raw const local).cast::<core::ffi::c_void>(),
            addr_len,
        )
    } < 0
        || unsafe { getsockname(fd.as_raw_fd(), &mut local, &mut slen) } < 0
        || slen != addr_len
        || local.family != AF_NETLINK as u16
        || local.groups != 0
        || local.pid == 0
    {
        return Err(UNSUPPORTED);
    }
    let pid = local.pid;
    let (req1, len1) = build_request(16, 1, pid, 3, 2, b"nl80211\0");
    send(fd.as_raw_fd(), &req1[..len1]).ok_or(UNSUPPORTED)?;
    let n1 = receive(fd.as_raw_fd(), reply, timeout).ok_or(UNSUPPORTED)?;
    let family_id = parse_family(&reply[..n1], 1, pid)?;
    Ok((fd, family_id, pid))
}

fn query(wanted: u32, command: u8, attr: u16, reply: &mut [u8; CAP], timeout: i32) -> Result<(usize, u16, u32), u8> {
    let (fd, family_id, pid) = family(reply, timeout)?;
    let wanted_le = wanted.to_le_bytes();
    let (req2, len2) = build_request(family_id, 2, pid, command, attr, &wanted_le);
    send(fd.as_raw_fd(), &req2[..len2]).ok_or(NOT_READY)?;
    let n2 = receive(fd.as_raw_fd(), reply, timeout).ok_or(NOT_READY)?;
    Ok((n2, family_id, pid))
}

// HE per-interface capabilities require a split report. Retry old kernels on a
// fresh socket so late multipart messages cannot contaminate the compact reply.
pub(super) fn wiphy(index: u32) -> Option<Vec<u8>> {
    if index > i32::MAX as u32 { return None; } // -1 means no wiphy filter
    let mut reply = [0u8; CAP];
    if let Some(report) = split::read(index, &mut reply) {
        return Some(report);
    }
    let (n, family_id, pid) = query(index, 1, 1, &mut reply, 40).ok()?;
    (header(&reply[..n], family_id, 2, pid, 3) == OK).then(|| reply[20..n].to_vec())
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
    if args.len() != 1 {
        return result_frame(INVALID);
    }
    let Some(wanted) = parse_ifindex(args[0].as_bytes()) else {
        return result_frame(INVALID);
    };
    probe_kernel(wanted)
}

pub(crate) fn run_os(args: &[OsString]) -> i32 {
    let out = probe_os_args(args);
    let mut written = 0usize;
    while written < out.len() {
        let rc = unsafe { write(1, out[written..].as_ptr(), out.len() - written) };
        if rc <= 0 {
            return 1;
        }
        written += rc as usize;
    }
    0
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

    pub(super) fn genl_msg(msg_type: u16, flags: u16, seq: u32, pid: u32, cmd: u8, attrs: &[u8]) -> Vec<u8> {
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
