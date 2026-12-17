// SPDX-License-Identifier: GPL-3.0-or-later
//! Keep temporary entry-point rules scoped to a confirmed projection AP.
//! The only writable objects are our exact INPUT reference and our private chain.
use super::link::{wireless, Addresses, LocalV4};
use crate::{path, sys::child::capture};
use std::{
    net::{Ipv4Addr, Ipv6Addr},
    os::unix::fs::MetadataExt,
    path::PathBuf,
    process::Command,
    sync::atomic::AtomicBool,
    time::{Duration, Instant},
};

const CHAIN: &str = "DANPUNG_PROJ";
const AA: &str = "40515";
const CP: &str = "7000";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Network {
    V4(LocalV4),
    V6(Ipv6Addr),
}

impl Network {
    fn ranges(self) -> (String, String) {
        match self {
            Self::V4(local) => (
                format!("{}/{}", local.network(), local.prefix),
                local.host.to_string(),
            ),
            Self::V6(host) => ("fe80::/10".into(), host.to_string()),
        }
    }

    fn parse(src: &str, dst: &str, v6: bool) -> Option<Self> {
        if v6 {
            let host: Ipv6Addr = dst.strip_suffix("/128").unwrap_or(dst).parse().ok()?;
            (src == "fe80::/10" && host.is_unicast_link_local()).then_some(Self::V6(host))
        } else {
            let host: Ipv4Addr = dst.strip_suffix("/32").unwrap_or(dst).parse().ok()?;
            let (_, prefix) = src.split_once('/')?;
            let local = Self::V4(LocalV4::new(host, prefix.parse().ok()?)?);
            (src == local.ranges().0).then_some(local)
        }
    }
}

#[derive(Clone, PartialEq, Eq, Debug)]
struct Rule {
    iface: String,
    network: Network,
    port: &'static str,
}

impl Rule {
    fn command(&self, action: &str) -> Vec<String> {
        let (src, dst) = self.network.ranges();
        [
            action,
            CHAIN,
            "-s",
            &src,
            "-d",
            &dst,
            "-i",
            &self.iface,
            "-p",
            "tcp",
            "-m",
            "tcp",
            "--dport",
            self.port,
            "--syn",
            "-j",
            "ACCEPT",
        ]
        .map(String::from)
        .to_vec()
    }

    // Accept only our own rule shape, including the canonical spelling of --syn
    // printed by the KitKat xtables tools. Do not replay arbitrary listing tokens.
    fn parse(args: &[&str], v6: bool) -> Option<Self> {
        let ["-s", src, "-d", dst, "-i", iface, "-p", "tcp", "-m", "tcp", "--dport", port, flags @ .., "-j", "ACCEPT"] =
            args
        else {
            return None;
        };
        let port = match *port {
            AA if !v6 => AA,
            CP => CP,
            _ => return None,
        };
        if !wireless(iface)
            || !matches!(
                flags,
                ["--syn"]
                    | ["--tcp-flags", "FIN,SYN,RST,ACK", "SYN"]
                    | ["--tcp-flags", "SYN,RST,ACK,FIN", "SYN"]
            )
        {
            return None;
        }
        Some(Self {
            iface: (*iface).into(),
            network: Network::parse(src, dst, v6)?,
            port,
        })
    }
}

#[derive(Debug, Default, PartialEq, Eq)]
struct Table {
    deny: bool,
    exists: bool,
    jumps: Vec<String>,
    rules: Vec<Rule>,
    hits: Hits,
}

// Counters belong to the lifetime of an installed rule, not to a particular
// phone or session. Keep only zero / nonzero / unavailable, never their values.
#[derive(Default, Debug, Clone, Copy, PartialEq, Eq)]
struct Hits {
    aa: Option<bool>,
    cp: Option<bool>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum State {
    Inactive,
    Allowed,
    Applied,
    Zero,
    Hit,
    Missing,
    Reload,
    Conflict,
    Error,
}

impl State {
    pub(super) fn parse(text: &str) -> Option<Self> {
        [
            Self::Inactive,
            Self::Allowed,
            Self::Applied,
            Self::Zero,
            Self::Hit,
            Self::Missing,
            Self::Reload,
            Self::Conflict,
            Self::Error,
        ]
        .into_iter()
        .find(|s| s.code() == text)
    }

    pub(super) fn display(self) -> &'static str {
        match self {
            Self::Inactive => "대기",
            Self::Allowed => "기본 허용",
            Self::Applied => "예외 적용",
            Self::Zero => "예외 적용 · 요청 0건",
            Self::Hit => "예외 적용 · 요청 감지",
            Self::Missing => "도구 없음",
            Self::Reload => "정책 갱신 중",
            Self::Conflict => "규칙 충돌",
            Self::Error => "확인 실패",
        }
    }

    pub(super) fn code(self) -> &'static str {
        match self {
            Self::Inactive => "off",
            Self::Allowed => "pass",
            Self::Applied => "active",
            Self::Zero => "zero",
            Self::Hit => "hit",
            Self::Missing => "missing",
            Self::Reload => "reload",
            Self::Conflict => "conflict",
            Self::Error => "error",
        }
    }

    fn observed(self, hit: Option<bool>) -> Self {
        match (self, hit) {
            (Self::Applied, Some(true)) => Self::Hit,
            (Self::Applied, Some(false)) => Self::Zero,
            _ => self,
        }
    }
}

type Result<T> = std::result::Result<T, State>;

impl Table {
    fn read(text: &str, v6: bool) -> Result<Self> {
        let mut policy = None;
        let mut table = Table::default();
        if !text.ends_with('\n') || text.contains('\0') {
            return Err(State::Error);
        }
        for line in text.lines() {
            if !line.contains(CHAIN) && !line.starts_with("-P INPUT ") {
                continue;
            }
            let mut args: Vec<_> = line.split_ascii_whitespace().collect();
            // KitKat -S -v puts "-c packets bytes" at the end of the policy or
            // immediately before the jump. These tokens never enter a command.
            let mut hit = None;
            if let Some(at) = args.iter().position(|word| *word == "-c") {
                if !matches!(&args[at..], ["-c", _, _] | ["-c", _, _, "-j", _]) {
                    return Err(State::Conflict);
                }
                let count = |word: &str| {
                    if !word.bytes().all(|b| b.is_ascii_digit()) {
                        return Err(State::Conflict);
                    }
                    word.parse::<u64>().map_err(|_| State::Conflict)
                };
                hit = Some(count(args[at + 1])? > 0);
                count(args[at + 2])?;
                args.drain(at..at + 3);
            }
            match args.as_slice() {
                ["-P", "INPUT", p @ ("ACCEPT" | "DROP")] if policy.is_none() => {
                    policy = Some(*p == "DROP");
                }
                ["-N", CHAIN] if !table.exists => table.exists = true,
                ["-A", "INPUT", "-i", iface, "-j", CHAIN]
                    if wireless(iface) && table.jumps.len() < 4 =>
                {
                    table.jumps.push((*iface).into());
                }
                ["-A", CHAIN, fields @ ..] if table.rules.len() < 4 => {
                    let rule = Rule::parse(fields, v6).ok_or(State::Conflict)?;
                    if rule.port == AA {
                        table.hits.aa = hit;
                    } else {
                        table.hits.cp = hit;
                    }
                    table.rules.push(rule);
                }
                // A different owner or unexpected rule must not be edited.
                _ => return Err(State::Conflict),
            }
        }
        table.deny = policy.ok_or(State::Error)?;
        if !table.exists && (!table.jumps.is_empty() || !table.rules.is_empty()) {
            return Err(State::Conflict);
        }
        Ok(table)
    }

    fn matches(&self, want: &[Rule]) -> bool {
        if let Some(first) = want.first() {
            self.exists && self.jumps == [first.iface.as_str()] && self.rules == want
        } else {
            !self.exists
        }
    }

    fn remove(&self, io: &mut impl Filter) -> Result<()> {
        if !self.exists {
            return Ok(());
        }
        // Detach before removing rules. Never flush a chain or remove by line number.
        for iface in &self.jumps {
            io.exec(&["-D", "INPUT", "-i", iface, "-j", CHAIN].map(String::from))?;
        }
        for rule in &self.rules {
            io.exec(&rule.command("-D"))?;
        }
        io.exec(&["-X", CHAIN].map(String::from))?;
        Ok(())
    }
}

trait Filter {
    fn exec(&mut self, args: &[String]) -> Result<String>;
    fn inspect(&mut self, v6: bool) -> Result<Table> {
        self.exec(&["-S".into(), "-v".into()])
            .and_then(|s| Table::read(&s, v6))
            .or_else(|_| Table::read(&self.exec(&["-S".into()])?, v6))
    }
}

struct SystemFilter {
    binary: PathBuf,
    deadline: Instant,
}
impl SystemFilter {
    fn open(v6: bool) -> Result<Self> {
        let name = if v6 { "ip6tables" } else { "iptables" };
        let binary = ["/system/bin", "/system/xbin"]
            .iter()
            .map(|bin| path(bin).join(name))
            .find(|p| {
                p.canonicalize().is_ok_and(|real| {
                    real.starts_with(path("/system"))
                        && real.metadata().is_ok_and(|m| {
                            m.is_file()
                                && m.uid() == 0
                                && m.mode() & 0o022 == 0
                                && m.mode() & 0o111 != 0
                        })
                })
            })
            .ok_or(State::Missing)?;
        Ok(Self {
            binary,
            deadline: Instant::now() + Duration::from_millis(1200),
        })
    }
}
impl Filter for SystemFilter {
    fn exec(&mut self, args: &[String]) -> Result<String> {
        let remaining = self.deadline.saturating_duration_since(Instant::now());
        let result = capture(
            Command::new(&self.binary)
                .env_clear()
                .env("PATH", "/system/bin:/system/xbin")
                .env("LD_LIBRARY_PATH", "/vendor/lib:/system/lib")
                .env("LC_ALL", "C")
                .args(args),
            &AtomicBool::new(false),
            192 * 1024,
            remaining.min(Duration::from_millis(450)),
        );
        if !result.complete {
            return Err(State::Error);
        }
        String::from_utf8(result.bytes).map_err(|_| State::Error)
    }
}

fn install(io: &mut impl Filter, want: &[Rule], v6: bool) -> Result<Hits> {
    let first = want.first().ok_or(State::Error)?;
    io.exec(&["-N", CHAIN].map(String::from))?;
    for rule in want {
        io.exec(&rule.command("-A"))?;
    }
    // Publish the link last. A partially prepared chain cannot admit traffic.
    io.exec(&["-I", "INPUT", "1", "-i", &first.iface, "-j", CHAIN].map(String::from))?;
    let check = io.inspect(v6)?;
    if !check.deny || !check.matches(want) {
        return Err(State::Error);
    }
    Ok(check.hits)
}

fn reconcile(io: &mut impl Filter, wanted: &[Rule], v6: bool) -> Result<(State, Hits)> {
    let table = io.inspect(v6)?;
    let want = if table.deny { wanted } else { &[] };
    if !table.matches(want) {
        table.remove(io)?;
        if !want.is_empty() {
            match install(io, want, v6) {
                Ok(hits) => return Ok((State::Applied, hits)),
                Err(e) => {
                    if let Ok(partial) = io.inspect(v6) {
                        let _ = partial.remove(io);
                    }
                    return Err(e);
                }
            }
        }
    }
    let state = if wanted.is_empty() {
        State::Inactive
    } else if table.deny {
        State::Applied
    } else {
        State::Allowed
    };
    Ok((state, table.hits))
}

#[derive(Default, Clone, Debug, PartialEq, Eq)]
pub(super) struct Access {
    v4: Vec<Rule>,
    v6: Vec<Rule>,
}

impl Access {
    pub(super) fn new(iface: &str, addresses: Addresses) -> Self {
        let mut plan = Self::default();
        if !wireless(iface) {
            return plan;
        }
        if let Some(local) = addresses.v4 {
            plan.v4.push(Rule {
                iface: iface.into(),
                network: Network::V4(local),
                port: AA,
            });
            if addresses.v6.is_none() {
                plan.v4.push(Rule {
                    iface: iface.into(),
                    network: Network::V4(local),
                    port: CP,
                });
            }
        }
        // Match StartSession.addresses(): prefer link-local IPv6, fall back to private IPv4.
        if let Some(host) = addresses.v6 {
            plan.v6.push(Rule {
                iface: iface.into(),
                network: Network::V6(host),
                port: CP,
            });
        }
        plan
    }

    pub(super) fn empty(&self) -> bool {
        self.v4.is_empty() && self.v6.is_empty()
    }
}

#[derive(Default)]
struct Family {
    previous: Option<Vec<Rule>>,
    result: Option<State>,
    hits: Hits,
    next: u64,
}
impl Family {
    fn update(&mut self, wanted: &[Rule], v6: bool, reload: bool, now: u64) -> State {
        if reload && !wanted.is_empty() {
            if self
                .previous
                .as_ref()
                .is_some_and(|old| !old.is_empty() && old != wanted)
            {
                // A reload must not keep an old AP's address authorized after handover.
                self.update(&[], v6, false, now);
            }
            self.next = 0;
            return State::Reload;
        }
        if self.previous.as_deref() == Some(wanted) && now < self.next {
            if let Some(result) = self.result {
                return result;
            }
        }
        let (state, hits) = SystemFilter::open(v6)
            .and_then(|mut io| reconcile(&mut io, wanted, v6))
            .unwrap_or_else(|e| (e, Hits::default()));
        self.hits = hits;
        // No periodic commands for a cleared, unused family. Reconcile on AP changes,
        // service restarts, rule reload, or a bounded interval while the AP is in use.
        self.next = match state {
            State::Inactive => u64::MAX,
            State::Applied | State::Allowed => now.saturating_add(15_000),
            State::Missing | State::Conflict => now.saturating_add(30_000),
            _ => now.saturating_add(3_000),
        };
        self.previous = Some(wanted.to_vec());
        self.result = Some(state);
        state
    }
}

#[derive(Default)]
pub(super) struct Policy {
    v4: Family,
    v6: Family,
}
impl Policy {
    pub(super) fn apply(&mut self, access: &Access, reload: bool, now: u64) -> (State, State) {
        let v4 = self.v4.update(&access.v4, false, reload, now);
        let v6 = self.v6.update(&access.v6, true, reload, now);
        let aa = if access.v4.is_empty() {
            State::Inactive
        } else {
            v4
        };
        let cp = if access.v6.is_empty() {
            aa.observed(self.v4.hits.cp)
        } else {
            v6.observed(self.v6.hits.cp)
        };
        (aa.observed(self.v4.hits.aa), cp)
    }
    pub(super) fn close(&mut self) {
        self.v4.next = 0;
        self.v6.next = 0;
        let _ = self.apply(&Access::default(), false, 0);
    }
}

#[cfg(test)]
mod tests;
