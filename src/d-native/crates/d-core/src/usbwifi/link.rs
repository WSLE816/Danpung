// SPDX-License-Identifier: GPL-3.0-or-later
//! Resolve the addresses again in the receiving process. The pipe carries no addresses.
use crate::path;
use std::{
    ffi::{c_char, c_void, CStr},
    fs,
    net::{Ipv4Addr, Ipv6Addr},
    ptr,
};

pub(crate) fn wireless(name: &str) -> bool {
    // The independent DL3 AP uses one fixed name. Do not match its secondary port.
    if name == "dl3ap0" {
        return true;
    }
    ["wlan", "rtwlan", "ap", "uap", "softap", "ra", "ath"]
        .iter()
        .any(|prefix| {
            name.strip_prefix(prefix).is_some_and(|suffix| {
                (1..=3).contains(&suffix.len()) && suffix.bytes().all(|b| b.is_ascii_digit())
            })
        })
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(super) struct LocalV4 {
    pub host: Ipv4Addr,
    pub prefix: u8,
}
impl LocalV4 {
    pub(super) fn new(host: Ipv4Addr, prefix: u8) -> Option<Self> {
        // Limit a grant to the directly attached private AP segment, at most one /24.
        if !host.is_private() || !(24..=30).contains(&prefix) {
            return None;
        }
        let bits = u32::from(host);
        let hosts = u32::MAX >> prefix;
        (!matches!(bits & hosts, 0) && bits & hosts != hosts).then_some(Self { host, prefix })
    }

    pub(super) fn network(self) -> Ipv4Addr {
        (u32::from(self.host) & (u32::MAX << (32 - self.prefix))).into()
    }
}

#[derive(Default, Debug, Clone, Copy, PartialEq, Eq)]
pub(super) struct Addresses {
    pub v4: Option<LocalV4>,
    pub v6: Option<Ipv6Addr>,
}

// Linux getifaddrs ABI. Every pointer is owned by the list until freeifaddrs.
#[repr(C)]
struct Entry {
    next: *const Entry,
    name: *const c_char,
    flags: u32,
    addr: *const u8,
    mask: *const u8,
    broadcast: *const c_void,
    data: *const c_void,
}

unsafe extern "C" {
    fn getifaddrs(list: *mut *const Entry) -> i32;
    fn freeifaddrs(list: *const Entry);
}
struct List(*const Entry);
impl Drop for List {
    fn drop(&mut self) {
        // SAFETY: only constructed after a successful getifaddrs call.
        unsafe { freeifaddrs(self.0) }
    }
}

fn insert_one<T: Copy + Eq>(slot: &mut Option<T>, value: T) -> Option<()> {
    if slot.is_some_and(|before| before != value) {
        return None;
    }
    *slot = Some(value);
    Some(())
}

fn interface_id(name: &str) -> Option<u32> {
    let id: u32 = fs::read_to_string(path("/sys/class/net").join(name).join("ifindex"))
        .ok()?
        .trim()
        .parse()
        .ok()?;
    (id > 0).then_some(id)
}

pub(super) fn addresses(name: &str, expected: u32) -> Option<Addresses> {
    if !wireless(name) {
        return None;
    }
    let index = interface_id(name)?;
    if index != expected {
        return None;
    }
    let mut list = ptr::null();
    // SAFETY: list is writable, and we inspect the result only on success.
    if unsafe { getifaddrs(&mut list) } != 0 || list.is_null() {
        return None;
    }
    let owner = List(list);
    let mut cursor = owner.0;
    let mut result = Addresses::default();
    // SAFETY: entries, names and sockaddr pointers stay valid for the lifetime of owner.
    while let Some(entry) = unsafe { cursor.as_ref() } {
        cursor = entry.next;
        if entry.name.is_null()
            || entry.addr.is_null()
            || entry.flags & 1 == 0
            // SAFETY: getifaddrs provides a terminated name on this non-null entry.
            || unsafe { CStr::from_ptr(entry.name) }.to_bytes() != name.as_bytes()
        {
            continue;
        }
        // SAFETY: each non-null Linux sockaddr starts with a sa_family_t.
        let family = unsafe { entry.addr.cast::<u16>().read_unaligned() };
        match family {
            2 => {
                // SAFETY: as above, with the mask independently checked before use.
                if entry.mask.is_null() || unsafe { entry.mask.cast::<u16>().read_unaligned() } != 2
                {
                    return None;
                }
                // SAFETY: AF_INET guarantees four byte-aligned octets at offset 4.
                let host = Ipv4Addr::from(unsafe { entry.addr.add(4).cast::<[u8; 4]>().read() });
                if host.is_link_local() {
                    continue;
                }
                let mask =
                    // SAFETY: the mask is also AF_INET, in network byte order.
                    u32::from_be_bytes(unsafe { entry.mask.add(4).cast::<[u8; 4]>().read() });
                let prefix = mask.leading_ones();
                if prefix == 0 || mask != u32::MAX << (32 - prefix) {
                    return None;
                }
                insert_one(&mut result.v4, LocalV4::new(host, prefix as u8)?)?;
            }
            10 => {
                // SAFETY: AF_INET6 guarantees 16 byte-aligned octets at offset 8.
                let host = Ipv6Addr::from(unsafe { entry.addr.add(8).cast::<[u8; 16]>().read() });
                if host.is_unicast_link_local() {
                    insert_one(&mut result.v6, host)?;
                }
            }
            _ => {}
        }
    }
    (interface_id(name) == Some(index) && result != Addresses::default()).then_some(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn private_ap_addresses_only() {
        for (s, bits, want) in [
            ("192.168.0.1", 24, "192.168.0.0"),
            ("192.168.43.1", 24, "192.168.43.0"),
            ("192.168.50.1", 24, "192.168.50.0"),
            ("172.26.1.197", 30, "172.26.1.196"),
            ("10.10.1.143", 27, "10.10.1.128"),
        ] {
            let net = LocalV4::new(s.parse().unwrap(), bits).unwrap();
            assert_eq!(net.network().to_string(), want);
        }
        for s in [
            "0.0.0.0",
            "127.0.0.1",
            "192.168.0.255",
            "192.168.0.0",
            "100.64.1.1",
            "203.0.113.4",
            "169.254.1.1",
        ] {
            assert!(LocalV4::new(s.parse().unwrap(), 24).is_none());
        }
        for bits in [0, 1, 8, 16, 23, 31, 32, 33, 255] {
            assert!(LocalV4::new("10.0.0.1".parse().unwrap(), bits).is_none());
        }
        let mut one = None;
        assert!(insert_one(&mut one, 1).is_some());
        assert!(insert_one(&mut one, 1).is_some());
        assert!(insert_one(&mut one, 2).is_none());
        for iface in [
            "",
            "lo",
            "eth0",
            "p2p0",
            "wlan",
            "wlan0/..",
            "rtwlan-1",
            "dl3ap",
            "dl3ap1",
            "dl3ap00",
            "dl3ap0+",
            "kpp0",
            "wlan0+",
            "wlx0123456789ab",
        ] {
            assert!(!wireless(iface));
        }
        for iface in [
            "wlan0", "rtwlan1", "wlan12", "ap0", "softap2", "uap4", "ath0", "ra0", "dl3ap0",
        ] {
            assert!(wireless(iface));
        }
    }
}
