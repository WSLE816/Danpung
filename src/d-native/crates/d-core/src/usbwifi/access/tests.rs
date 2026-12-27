// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;

fn sync(io: &mut impl Filter, wanted: &[Rule], v6: bool) -> Result<State> {
    reconcile(io, wanted, v6).map(|(state, _)| state)
}

const OTHER: &str =
    "-N OEM\n-A INPUT -i wlan0 -j OEM\n-A OEM -m state --state ESTABLISHED,RELATED -j ACCEPT\n";

#[derive(Default)]
struct Mock {
    listing: String,
    writes: usize,
    reads: usize,
    interrupt: Option<usize>,
    accept_after: bool,
}
impl Mock {
    fn new() -> Self {
        Self {
            listing: format!("-P INPUT DROP\n{OTHER}"),
            ..Self::default()
        }
    }
}
impl Filter for Mock {
    fn exec(&mut self, args: &[String]) -> Result<String> {
        if args == ["-S"] || args == ["-S", "-v"] {
            self.reads += 1;
            return Ok(self.listing.clone());
        }
        self.writes += 1;
        if self.interrupt == Some(self.writes) {
            return Err(State::Error);
        }
        assert!(!args
            .iter()
            .any(|s| matches!(s.as_str(), "-F" | "-P" | "OEM" | "OUTPUT" | "FORWARD")));
        let cmd = args
            .join(" ")
            .replace("--syn", "--tcp-flags FIN,SYN,RST,ACK SYN");
        let row = match args[0].as_str() {
            "-N" | "-A" => cmd,
            "-I" => cmd.replace("-I INPUT 1", "-A INPUT"),
            "-X" | "-D" => {
                let row = if args[0] == "-X" {
                    cmd.replacen("-X", "-N", 1)
                } else {
                    cmd.replacen("-D", "-A", 1)
                };
                assert!(self.listing.contains(&row), "unknown row {row}");
                self.listing = self.listing.replacen(&(row + "\n"), "", 1);
                return Ok(String::new());
            }
            _ => panic!("unexpected operation"),
        };
        self.listing += &(row + "\n");
        if args[0] == "-I" && self.accept_after {
            self.listing = self.listing.replace("INPUT DROP", "INPUT ACCEPT");
        }
        Ok(String::new())
    }
}

fn address(last: u8, ipv6: bool) -> Addresses {
    Addresses {
        v4: LocalV4::new(Ipv4Addr::new(192, 168, last, 1), 24),
        v6: ipv6.then(|| "fe80::5".parse().unwrap()),
    }
}

#[test]
fn per_protocol_counters_are_observations_only() {
    let plan = Access::new("wlan0", address(0, false));
    let mut io = Mock::new();
    let (_, first) = reconcile(&mut io, &plan.v4, false).unwrap();
    assert_eq!(first, Hits::default());
    let writes = io.writes;
    io.listing = io
        .listing
        .replace("INPUT DROP", "INPUT DROP -c 7 2048")
        .replace("-j DANPUNG_PROJ", "-c 44 6666 -j DANPUNG_PROJ")
        .replace("ACK SYN -j ACCEPT", "ACK SYN -c 0 0 -j ACCEPT")
        .replacen("SYN -c 0 0", "SYN -c 37 1492", 1);
    let (state, hits) = reconcile(&mut io, &plan.v4, false).unwrap();
    assert_eq!(state.observed(hits.aa), State::Hit);
    assert_eq!(state.observed(hits.cp), State::Zero);
    assert_eq!(io.writes, writes);
    assert_eq!(State::Allowed.observed(Some(true)), State::Allowed);
    for bad in [
        "-c x 0",
        "-c 1 2 -c 3 4",
        "-c 0",
        "-c -1 2",
        "-c 18446744073709551616 1",
    ] {
        let text = io.listing.replace("-c 37 1492", bad);
        assert_eq!(Table::read(&text, false), Err(State::Conflict));
    }
}

#[test]
fn lifetimes_with_stock_grt_and_external_interfaces() {
    for (iface, subnet) in [("wlan0", 0), ("rtwlan0", 50), ("wlan1", 43), ("dl3ap0", 43), ("tether", 87)] {
        let mut io = Mock::new();
        let base = io.listing.clone();
        let plan = Access::new(iface, address(subnet, false));
        assert_eq!(sync(&mut io, &plan.v4, false), Ok(State::Applied));
        assert_eq!(io.writes, 4);
        let joined =
            format!("-s 192.168.{subnet}.0/24 -d 192.168.{subnet}.1 -i {iface} -p tcp -m tcp");
        assert!(io.listing.contains(&format!(
            "{joined} --dport 40515 --tcp-flags FIN,SYN,RST,ACK SYN"
        )));
        assert!(io.listing.contains(&format!(
            "{joined} --dport 7000 --tcp-flags FIN,SYN,RST,ACK SYN"
        )));
        let first = io.listing.clone();
        for _ in 0..20 {
            assert_eq!(sync(&mut io, &plan.v4, false), Ok(State::Applied));
        }
        assert_eq!(io.listing, first);
        assert_eq!(io.writes, 4);
        // OEM reload removed all our rules.
        io.listing.clone_from(&base);
        assert_eq!(sync(&mut io, &plan.v4, false), Ok(State::Applied));
        assert_eq!(io.listing, first);
        // USB adapter replacement and a new AP. Remove the old grant first.
        let next = Access::new("rtwlan2", address(87, false));
        assert_eq!(sync(&mut io, &next.v4, false), Ok(State::Applied));
        assert!(!io.listing.contains(&joined));
        assert!(io.listing.contains("192.168.87.1 -i rtwlan2"));
        assert_eq!(sync(&mut io, &[], false), Ok(State::Inactive));
        assert_eq!(io.listing, base);
    }
}

#[test]
fn cp_uses_its_advertised_family_and_aa_stays_v4() {
    let dual = Access::new("wlan0", address(0, true));
    let mut v4 = Mock::new();
    let mut v6 = Mock::new();
    assert_eq!(sync(&mut v4, &dual.v4, false), Ok(State::Applied));
    assert_eq!(sync(&mut v6, &dual.v6, true), Ok(State::Applied));
    assert!(v4.listing.contains("40515") && !v4.listing.contains("7000"));
    assert!(!v6.listing.contains("40515") && v6.listing.contains("7000"));
    assert!(v6.listing.contains("-s fe80::/10 -d fe80::5 -i wlan0"));
    assert_eq!(sync(&mut v6, &[], true), Ok(State::Inactive));
    assert_eq!(v6.listing, Mock::new().listing);
    assert!(Access::new("eth0", address(0, true)).empty());
    assert!(Access::new("wlan0", Addresses::default()).empty());
}

#[test]
fn default_accept_is_untouched_and_policy_changes_revoke() {
    let mut io = Mock::new();
    let target = Access::new("wlan0", address(0, false));
    io.listing = io.listing.replace("INPUT DROP", "INPUT ACCEPT");
    let open = io.listing.clone();
    assert_eq!(sync(&mut io, &target.v4, false), Ok(State::Allowed));
    assert_eq!(io.writes, 0);
    io.listing = Mock::new().listing;
    assert_eq!(sync(&mut io, &target.v4, false), Ok(State::Applied));
    io.listing = io.listing.replace("INPUT DROP", "INPUT ACCEPT");
    assert_eq!(sync(&mut io, &target.v4, false), Ok(State::Allowed));
    assert_eq!(io.listing, open);
    io.listing = Mock::new().listing;
    io.accept_after = true;
    assert_eq!(sync(&mut io, &target.v4, false), Err(State::Error));
    assert_eq!(io.listing, open);
}

#[test]
fn partial_install_and_deletion_are_recoverable() {
    let target = Access::new("wlan0", address(0, false));
    for fail_at in 1..=8 {
        let mut io = Mock::new();
        io.interrupt = Some(fail_at);
        let base = io.listing.clone();
        if fail_at <= 4 {
            assert_eq!(sync(&mut io, &target.v4, false), Err(State::Error));
            assert!(!io.listing.contains("-j DANPUNG_PROJ"));
        } else {
            assert_eq!(sync(&mut io, &target.v4, false), Ok(State::Applied));
            assert_eq!(sync(&mut io, &[], false), Err(State::Error));
        }
        assert_eq!(sync(&mut io, &[], false), Ok(State::Inactive));
        assert_eq!(io.listing, base);
    }
}

#[test]
fn untrusted_or_incomplete_reports_never_trigger_writes() {
    let plan = Access::new("wlan0", address(0, false));
    for bad in [
        "",
        "-P FORWARD DROP\n",
        "-P INPUT DR",
        "-P INPUT DROP\n-P INPUT ACCEPT\n",
        "-P INPUT DROP\n-N DANPUNG_PROJ\n-A DANPUNG_PROJ -j ACCEPT\n",
        "-P INPUT DROP\n-N DANPUNG_PROJ\n-A INPUT -j DANPUNG_PROJ\n",
        "-P INPUT DROP\n-N DANPUNG_PROJ\n-A FORWARD -i wlan0 -j DANPUNG_PROJ\n",
        "-P INPUT DROP\n-N DANPUNG_PROJ\n-A INPUT -i eth0 -j DANPUNG_PROJ\n",
    ] {
        let mut io = Mock {
            listing: bad.into(),
            ..Mock::default()
        };
        assert!(sync(&mut io, &plan.v4, false).is_err());
        assert_eq!(io.writes, 0);
    }
    let mut io = Mock::new();
    sync(&mut io, &plan.v4, false).unwrap();
    for (from, to) in [
        ("--dport 40515", "--dport 22"),
        ("-p tcp", "-p udp"),
        ("192.168.0.0/24", "192.168.0.0/16"),
        ("-i wlan0", "-i wlan0+"),
        ("192.168.0.1", "192.168.1.1"),
        ("FIN,SYN,RST,ACK SYN", "SYN,ACK ACK"),
        ("--dport 7000", "--sport 7000"),
    ] {
        let mut foreign = Mock {
            listing: io.listing.replace(from, to),
            ..Mock::default()
        };
        assert_eq!(sync(&mut foreign, &[], false), Err(State::Conflict));
        assert_eq!(foreign.writes, 0);
    }
}
