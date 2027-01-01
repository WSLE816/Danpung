// SPDX-License-Identifier: GPL-3.0-or-later
//! Event-driven projection coordination in the existing native supervisor.
//! No connection request, vehicle command or credential travels through this endpoint.
use crate::climate::{
    identity::Identities,
    platform::{self, Cred, PollFd, IN},
};
use crate::{path, prop};
use d_climate_wire::CallerRole;
use d_common::hub::{Event, Grant, AGE_MS, INTENT_MS, KEY, NAME, SIZE};
use std::{
    fs,
    io::{self, Read, Write},
    os::{
        fd::AsRawFd,
        linux::net::SocketAddrExt,
        unix::net::{SocketAddr, UnixListener, UnixStream},
    },
    sync::atomic::{AtomicU32, Ordering},
    time::{Duration, Instant},
};

const PP: &str = "com.daudio.app.phoneprojection";
const AA: &str = "com.google.android.projection.sink";
const CP: &str = "com.daudio.app.dipo";
const IAP: &str = "com.tcc.iap2server";
const QUERY: &[u8; 4] = b"DHR1";
const LAYOUT: &[u8; 4] = b"DHL1";
const TIMELINE: &[u8; 4] = b"DHT1";
const BUTTONS: &[u8; 4] = b"DHB1";
const STATION: &[u8; 4] = b"DHE1";
mod timeline;
mod memory;

#[derive(Default, Clone, Copy, Debug)]
struct Slot {
    start: u64,
    pid: i32,
    generation: u64,
    seq: u32,
    flags: u32,
    since: u32,
    seen: u32,
    // Keep the process and sequence floor across sessions, discard its old observation.
    retired: bool,
}
#[derive(Default)]
struct Coordinator {
    grant: Grant,
    station: Option<(Instant, [u32; 3])>,
    roles: [Slot; 15],
    trace: timeline::Trace,
    trial: Option<Box<memory::Trial>>,
    off: bool,
    observed_cycle: Option<i32>,
    accepted: u64,
    rejected: u64,
    gaps: u64,
    duplicates: u64,
}
fn newer(seq: u32, old: u32) -> bool {
    (seq.wrapping_sub(old) as i32) > 0
}
fn advance(id: &mut u32) {
    *id = id.wrapping_add(1).max(1);
}
fn sessions(flags: u32) -> u32 {
    flags & (1 | 16 | 32)
}
impl Coordinator {
    fn station_timeout(&mut self, now: Instant) -> Option<i32> {
        let (at, owner) = self.station?;
        if self.off || owner != session_scope(self.grant) || now >= at {
            self.station = None;
            // A missing or expired cache cannot be consumed even if storage
            // cleanup fails. Never keep the event loop awake on a failed FS.
            // A newer lookup may have replaced the old file with a pending
            // request, or already saved a fresh result before arming the timer.
            // Revalidate scope and age under the cache lock, never unlink blindly.
            let _ = crate::ctl::ev::remaining();
            return None;
        }
        Some(at.saturating_duration_since(now).as_nanos().div_ceil(1_000_000) as i32)
    }

    fn new(epoch: u32, off: bool) -> Self {
        Self {
            grant: Grant {
                epoch: epoch.max(1),
                ..Grant::default()
            },
            off,
            ..Self::default()
        }
    }
    fn power(&mut self, off: bool) {
        self.observe_power(off, None);
    }

    // The coordinator may see only the final ON. Never retain a previous
    // selection or make an old client snapshot current across that gap.
    fn observe_power(&mut self, off: bool, cycle: Option<i32>) {
        let crossed = cycle.is_some() && self.observed_cycle != cycle;
        self.observed_cycle = cycle.or(self.observed_cycle);
        if self.off == off && (off || !crossed) {
            return;
        }
        self.off = off;
        self.roles = Default::default();
        self.trace = timeline::Trace::default();
        self.trial = None;
        advance(&mut self.grant.epoch);
        self.grant = Grant {
            epoch: self.grant.epoch,
            ..Grant::default()
        };
    }

    // Decide only the reminder. The coordinator must still process each
    // generation so that in-flight climate requests keep their owner checks.
    fn projection_start(&self, e: Event, pid: i32, start: u64) -> bool {
        const ACTIVE: u32 = 1;
        const WIRED: u32 = 32;
        if !matches!(e.source, 2 | 3) || e.flags & ACTIVE == 0 {
            return false;
        }
        let Some(old) = self.roles.get(e.source as usize) else { return false };
        if old.flags & ACTIVE == 0 || (old.pid, old.start) != (pid, start) {
            return true;
        }
        // DiPO also advances the task generation on REPEATED_WIRED.
        // An END followed by a start advances twice, even if END was lost.
        let repeat = e.source == 3 && old.flags & e.flags & WIRED != 0
            && e.generation == old.generation.wrapping_add(1);
        e.generation != old.generation && !repeat
    }

    // A source publishes the whole current snapshot. A gap never replays missing effects.
    fn apply(&mut self, e: Event, pid: i32, start: u64, now: u32) -> bool {
        if !e.valid()
            || e.epoch != self.grant.epoch
            || start == 0
            || pid <= 0
            || !(-20..=AGE_MS as i32).contains(&(now.wrapping_sub(e.ms) as i32))
        {
            return false;
        }
        if e.source == 8 {
            self.power(e.flags == 1);
            return true;
        }
        if self.off {
            return false;
        }
        // A timestamp inside the admitted skew window can be just ahead
        // of a coarse fallback clock. Never publish a future start, nor
        // renew an older selection by granting it another full timeout.
        let observed = if (now.wrapping_sub(e.ms) as i32) < 0 {
            now
        } else {
            e.ms
        };
        let begin = self.projection_start(e, pid, start);
        let Some(slot) = self.roles.get_mut(e.source as usize) else {
            return false;
        };
        let replaced = slot.pid != pid || slot.start != start;
        if replaced {
            if start <= slot.start {
                return false;
            }
        } else {
            if !newer(e.seq, slot.seq) || slot.retired && (observed.wrapping_sub(slot.seen) as i32) < 0 {
                return false;
            }
            let diff = e.seq.wrapping_sub(slot.seq);
            self.gaps = self.gaps.saturating_add(u64::from(diff.saturating_sub(1)));
            if !slot.retired && e.generation == slot.generation && e.flags == slot.flags {
                slot.seq = e.seq;
                slot.seen = observed;
                self.duplicates = self.duplicates.saturating_add(1);
                return true;
            }
        }
        let previous_owner = if matches!(e.source, 2 | 3) && e.flags & 1 == 0 {
            Some((pid, start))
        } else if begin && slot.flags & 1 != 0 {
            // The next generation arrived without a stop. A fresh process
            // may already have declared controls before its start message.
            Some((slot.pid, slot.start))
        } else {
            None
        };
        let changed = replaced || e.generation != slot.generation || slot.retired;
        let since = if changed || begin { observed } else { slot.since };
        let boundary = changed || sessions(slot.flags) != sessions(e.flags);
        *slot = Slot {
            pid,
            start,
            generation: e.generation,
            seq: e.seq,
            flags: e.flags,
            since,
            seen: observed,
            retired: false,
        };
        self.trace.observe(e, observed, begin, &self.roles);
        if let Some(owner) = previous_owner {
            for offset in [9, 11] {
                if let Some(previous) = self.roles.get_mut(e.source as usize + offset) {
                    if (previous.pid, previous.start) == owner {
                        previous.retired = true;
                        previous.seen = observed;
                    }
                }
            }
        }
        match e.source {
            1 => {
                if changed {
                    advance(&mut self.grant.selection);
                }
                let target = if e.flags & 16 != 0 { e.flags & 3 } else { 0 };
                self.grant.target = target;
                self.grant.until = if target == 0 {
                    0
                } else {
                    since.wrapping_add(INTENT_MS)
                };
            }
            2 if boundary => advance(&mut self.grant.aa),
            3 if boundary => advance(&mut self.grant.cp),
            _ => {}
        }
        true
    }
    fn button_report(&self, now: u32) -> String {
        use std::fmt::Write;
        let mut out = String::from("buttons");
        for src in [2usize, 3] {
            let (Some(app), Some(view)) = (self.roles.get(src), self.roles.get(src + 11)) else {
                continue;
            };
            if app.flags & 1 == 0 || view.retired || view.pid == 0
                || (view.pid, view.start) != (app.pid, app.start) {
                continue;
            }
            // A declaration may precede activation. Never carry an old
            // registration over a new session whose stop event was lost.
            if (app.since.wrapping_sub(view.seen) as i32) > 90_000 {
                continue;
            }
            let elapsed = (now.wrapping_sub(app.since) as i32).max(0);
            let _ = write!(out, " {src},{},{},{}", view.flags, view.generation, elapsed);
        }
        out
    }

    fn memory(&mut self, command: &[u8]) -> String {
        if command == memory::CLEAR || self.off || !crate::ctl::dev_on() {
            self.trial = None;
        } else if command == memory::ARM {
            self.trial = Some(Box::default());
        }
        self.trial.as_mut().map_or_else(|| "memory idle".into(), |t| t.report())
    }

    fn phone_selection(&self) -> u32 {
        let Some(layout) = self.roles.get(10) else { return 0 };
        // A replacement PP process cannot inherit its predecessor's evidence.
        if self.roles.get(1).is_some_and(|pp| pp.start > layout.start) {
            return 0;
        }
        layout.flags
    }

    fn report(&self, now: u32) -> String {
        let mut s=format!("hub v=1 epoch={} off={} selection={} target={} aa={} cp={} accepted={} rejected={} gaps={} duplicates={}",
            self.grant.epoch,u8::from(self.off),self.grant.selection,
            if self.grant.permits(1,now)&&self.grant.permits(2,now){0}else{self.grant.target},
            self.grant.aa,self.grant.cp,self.accepted,self.rejected,self.gaps,self.duplicates);
        for (id, slot) in self.roles.iter().take(10).enumerate().skip(1) {
            if slot.pid > 0 {
                use std::fmt::Write;
                let _ = write!(
                    s,
                    " s{id}={},{},{},{}",
                    slot.generation,
                    slot.seq,
                    slot.flags,
                    (now.wrapping_sub(slot.seen) as i32).max(0)
                );
            }
        }
        s
    }
}

fn encode(g: Grant) -> String {
    format!(
        "1;{};{};{};{};{};{}",
        g.epoch, g.selection, g.aa, g.cp, g.target, g.until
    )
}

pub(crate) fn clock_ms() -> Option<u32> {
    if let Some(ms) = d_common::hub::boot_ms() {
        return Some(ms);
    }
    // Older kernels without CLOCK_BOOTTIME can still report uptime in 10 ms units.
    let raw = fs::read_to_string("/proc/uptime").ok()?;
    let (sec, cs) = raw.split_ascii_whitespace().next()?.split_once('.')?;
    let frac = cs.get(..2)?.parse::<u32>().ok()?;
    Some(
        (sec.parse::<u64>().ok()? as u32)
            .wrapping_mul(1000)
            .wrapping_add(frac.saturating_mul(10)),
    )
}

fn address() -> io::Result<SocketAddr> {
    SocketAddr::from_abstract_name(NAME)
}
fn grant() -> Option<Grant> {
    Grant::parse(prop::get(KEY).ok()?.as_bytes())
}
// A phone session or ACC boundary invalidates a selection. Foreground,
// audio and PP screen events do not replace the connected phone.
fn session_scope(g: Grant) -> [u32; 3] {
    [g.epoch, g.aa, g.cp]
}
pub(crate) fn station_scope() -> Option<String> {
    let [epoch, aa, cp] = session_scope(grant()?);
    let cycle = prop::get("sys.danpung.accgen").ok()?;
    let cycle = if cycle.is_empty() { 0 } else { d_common::hub::cycle_value(cycle.as_bytes())? };
    (power_state() == Some(false)).then(|| format!("{cycle}.{epoch}.{aa}.{cp}"))
}
// A query can be the hub's first message after a complete OFF/ON while
// it slept. Let it publish the new epoch BEFORE sealing a lookup ticket.
// Never change a ticket's owner once the navigation request has begun.
pub(crate) fn prepare_station() -> io::Result<()> {
    for _ in 0..3 {
        match request(STATION, "ev ")?.as_str() {
            "ev empty" | "ev armed" => return Ok(()),
            "ev sync" => std::thread::sleep(Duration::from_millis(30)),
            _ => break,
        }
    }
    Err(io::ErrorKind::NotConnected.into())
}
pub(crate) fn watch_station() -> bool {
    request(STATION, "ev ").is_ok_and(|reply| reply == "ev armed")
}
pub(crate) fn power_cycle() -> Option<i32> {
    d_common::hub::cycle_value(prop::get("sys.danpung.accgen").ok()?.as_bytes())
}

pub(crate) fn power_state() -> Option<bool> {
    match prop::get("sys.danpung.accstop").ok()?.as_str() {
        "1" => Some(true),
        "0" => Some(false),
        _ => None,
    }
}

fn authenticate(ids: &Identities, cred: Cred, source: u32) -> Option<u64> {
    let package = match source {
        1 | 5 | 8 | 10 => PP,
        2 | 4 | timeline::AA | 13 => AA,
        3 | 7 | timeline::CP | 14 => CP,
        6 => IAP,
        9 => {
            let exe = fs::read_link(format!("/proc/{}/exe", cred.pid)).ok()?;
            if cred.uid != 0 || exe != std::env::current_exe().ok()? {
                return None;
            }
            return ids.start(cred.pid);
        }
        _ => return None,
    };
    ids.verify_app(cred, package).ok()
}

// An incomplete client holds only its own bounded slot. No private socket
// wait may consume the deadlines of an unrelated publisher or status query.
const IN_FLIGHT: usize = 16;
const FRAME_WAIT: Duration = Duration::from_millis(15);

struct Pending {
    stream: UnixStream,
    cred: Cred,
    frame: [u8; SIZE],
    filled: usize,
    due: Instant,
}

impl Pending {
    fn new(stream: UnixStream, cred: Cred) -> Self {
        Self {
            stream,
            cred,
            frame: [0; SIZE],
            filled: 0,
            due: Instant::now() + FRAME_WAIT,
        }
    }

    // None means that only this descriptor needs a later poll.
    fn receive(&mut self, ids: &Identities, hub: &mut Coordinator) -> io::Result<Option<bool>> {
        loop {
            if Instant::now() >= self.due {
                return Ok(Some(false));
            }
            let Some(rest) = self.frame.get_mut(self.filled..) else {
                return Ok(Some(false));
            };
            match self.stream.read(rest) {
                Ok(0) => return Ok(Some(false)),
                Ok(n) => self.filled += n,
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => return Ok(None),
                Err(e) => return Err(e),
            }
            let command = self.frame.get(..QUERY.len()).unwrap_or_default();
            let measurement = command == memory::ARM || command == memory::SHOW || command == memory::CLEAR;
            if self.filled >= QUERY.len()
                && (command == QUERY || command == LAYOUT || command == TIMELINE || command == BUTTONS || command == STATION || measurement)
            {
                if self.cred.uid != 0 && path("/") == std::path::Path::new("/") {
                    return Ok(Some(false));
                }
                if let Some(stopped) = power_state() {
                    hub.observe_power(stopped, power_cycle());
                }
                let text = if command == STATION {
                    let owner = session_scope(hub.grant);
                    if hub.off || grant().map(session_scope) != Some(owner) {
                        "ev sync".to_owned()
                    } else {
                        hub.station = crate::ctl::ev::remaining()
                            .map(|left| (Instant::now() + left, owner));
                        if hub.station.is_some() { "ev armed" } else { "ev empty" }.to_owned()
                    }
                } else if measurement {
                    hub.memory(command)
                } else if command == LAYOUT {
                    format!("layout {}", hub.phone_selection())
                } else if command == TIMELINE {
                    hub.trace.report()
                } else if command == BUTTONS {
                    hub.button_report(clock_ms().unwrap_or(0))
                } else {
                    hub.report(clock_ms().unwrap_or(0))
                };
                self.stream.write_all(text.as_bytes())?;
                return Ok(Some(true));
            }
            if self.filled == SIZE {
                return Ok(Some(apply_snapshot(&self.frame, self.cred, ids, hub)));
            }
        }
    }
    fn waiting(&mut self, ids: &Identities, hub: &mut Coordinator) -> bool {
        match self.receive(ids, hub) {
            Ok(None) => return true,
            Ok(Some(true)) => (),
            _ => hub.rejected = hub.rejected.saturating_add(1),
        }
        false
    }
}

fn apply_snapshot(frame: &[u8; SIZE], cred: Cred, ids: &Identities, hub: &mut Coordinator) -> bool {
    let Some(e) = Event::read(frame) else {
        return false;
    };
    let Some(start) = authenticate(ids, cred, e.source) else {
        return false;
    };
    let Some(ms) = clock_ms() else {
        return false;
    };
    if e.epoch != hub.grant.epoch {
        return false;
    }
    // The validated OEM power property is authoritative even if a previous event was lost.
    let stopped = power_state().unwrap_or(hub.off);
    hub.observe_power(stopped, power_cycle());
    if e.source == 8 && (e.flags == 1) != stopped {
        return false;
    }
    // ACCON may advance the epoch itself. Only the authenticated, fresh
    // power observer can initiate the opt-in task; no USB or screen wake.
    if e.source == 8 && !stopped && e.flags == 0 && e.valid()
        && (-20..=AGE_MS as i32).contains(&(ms.wrapping_sub(e.ms) as i32)) {
        crate::startup::observe();
    }
    if e.epoch != hub.grant.epoch {
        return e.source == 8;
    }
    let begin = hub.projection_start(e, cred.pid, start);
    if hub.apply(e, cred.pid, start, ms) {
        hub.accepted = hub.accepted.saturating_add(1);
        if let Some(trial) = hub.trial.as_mut() {
            trial.observe(e, begin, cred, start, hub.observed_cycle, hub.trace.foreground(e.source));
        }
        if begin {
            crate::incident::remind();
        }
        true
    } else {
        false
    }
}
fn disabled() -> bool {
    let dir = path("/data/nemesis/danpung-control");
    ["D.off", "D.off.safemode", "DCore.off", "DHealth.off"]
        .iter()
        .any(|s| dir.join(s).exists())
}

// Android's property service can close its socket even when a value did
// not become visible. Keep only the newest full grant. A short outage
// costs at most two timed retries, then only normal activity can retry.
struct Publisher {
    latest: Grant,
    failures: u8,
    due: Option<Instant>,
}
impl Publisher {
    fn published(latest: Grant) -> Self {
        Self {
            latest,
            failures: 0,
            due: None,
        }
    }

    fn flush(&mut self, latest: Grant, now: Instant, write: impl FnOnce(Grant) -> bool) {
        if self.latest != latest {
            *self = Self::published(latest);
        } else if self.failures == 0 || self.due.is_some_and(|due| now < due) {
            return;
        }
        if write(latest) {
            self.failures = 0;
            self.due = None;
        } else {
            self.failures = self.failures.saturating_add(1);
            self.due = match self.failures {
                1 => Some(now + Duration::from_millis(50)),
                2 => Some(now + Duration::from_millis(200)),
                _ => None,
            };
        }
    }
}

fn serve() -> io::Result<()> {
    let listener = UnixListener::bind_addr(&address()?)?;
    listener.set_nonblocking(true)?;
    let ids = Identities::new();
    let mut epoch = grant()
        .map(|g| g.epoch)
        .unwrap_or_else(|| clock_ms().unwrap_or(0) ^ std::process::id());
    advance(&mut epoch);
    let mut hub = Coordinator::new(epoch, power_state().unwrap_or(false));
    crate::ctl::ev::announce();
    // A restarted coordinator cannot attest to a previously cached phone.
    let _ = crate::ctl::ev::clear_cached();
    hub.observed_cycle = power_cycle();
    prop::set(KEY, &encode(hub.grant))?;
    // A cold start may precede PhoneProjection's first ACC observation.
    // The notice worker independently verifies Micom power in that case.
    crate::startup::observe();
    let mut publisher = Publisher::published(hub.grant);
    let mut pending = Vec::<Pending>::with_capacity(IN_FLIGHT);
    let mut polls = Vec::with_capacity(IN_FLIGHT + 1);
    loop {
        polls.clear();
        polls.push(PollFd::new(listener.as_raw_fd(), IN));
        let mut timeout = if hub.grant.target == 0 {
            -1
        } else {
            let left = hub
                .grant
                .until
                .wrapping_sub(clock_ms().unwrap_or(hub.grant.until));
            if left <= INTENT_MS + 20 {
                left as i32
            } else {
                0
            }
        };
        if let Some(ms) = hub.station_timeout(Instant::now()) {
            timeout = if timeout < 0 { ms } else { timeout.min(ms) };
        }
        if let Some(trial) = hub.trial.as_mut() {
            let now = Instant::now();
            trial.tick(now);
            if let Some(ms) = trial.wait(now) {
                timeout = if timeout < 0 { ms } else { timeout.min(ms) };
            }
        }
        if let Some(at) = publisher.due {
            let ms = at
                .saturating_duration_since(Instant::now())
                .as_nanos()
                .div_ceil(1_000_000) as i32;
            timeout = if timeout < 0 { ms } else { timeout.min(ms) };
        }
        for client in &pending {
            polls.push(PollFd::new(client.stream.as_raw_fd(), IN));
            let left = client.due.saturating_duration_since(Instant::now());
            let ms = left.as_nanos().div_ceil(1_000_000) as i32;
            timeout = if timeout < 0 { ms } else { timeout.min(ms) };
        }
        match platform::wait(&mut polls, timeout) {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            other => other?,
        }
        let mut it = polls.iter();
        let incoming = it.next().is_some_and(|fd| fd.revents != 0);
        if disabled() {
            hub.power(true);
            pending.clear();
            if incoming {
                let _ = platform::accept(&listener);
            }
        } else {
            // A fragment timeout is independent of the PP selection timer.
            if hub.grant.target != 0 {
                let left = hub
                    .grant
                    .until
                    .wrapping_sub(clock_ms().unwrap_or(hub.grant.until));
                if left == 0 || left > INTENT_MS + 20 {
                    hub.grant.target = 0;
                    hub.grant.until = 0;
                }
            }
            pending.retain_mut(|client| {
                let ready = it.next().is_some_and(|p| p.revents != 0);
                (!ready && Instant::now() < client.due) || client.waiting(&ids, &mut hub)
            });
            if incoming {
                match platform::accept(&listener) {
                    Ok((stream, cred)) => {
                        let mut client = Pending::new(stream, cred);
                        if client.waiting(&ids, &mut hub) {
                            if pending.len() < IN_FLIGHT {
                                pending.push(client);
                            } else {
                                hub.rejected = hub.rejected.saturating_add(1);
                            }
                        }
                    }
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::WouldBlock
                                | io::ErrorKind::Interrupted
                                | io::ErrorKind::ConnectionAborted
                                | io::ErrorKind::PermissionDenied
                        ) => (),
                    Err(e) => return Err(e),
                }
            }
        }
        publisher.flush(hub.grant, Instant::now(), |g| {
            prop::write(KEY, &encode(g)).is_ok() && grant() == Some(g)
        });
    }
}

pub(crate) fn start() {
    // No timer in the idle path. The process supervisor owns this thread's lifetime.
    let _ = std::thread::Builder::new()
        .name("DHub".into())
        .stack_size(256 * 1024)
        .spawn(|| {
            if let Err(e) = serve() {
                diagnostic!("DHub unavailable: {}", e.kind());
            }
        });
}

// A coordinator that was already absent cannot issue a veto at admission.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Owner(u32, u32, u32);
impl Owner {
    fn new(g: Grant, role: CallerRole) -> Self {
        Self(
            g.epoch,
            g.selection,
            if role == CallerRole::Aa { g.aa } else { g.cp },
        )
    }
}

/// Capture the power cycle independently of the optional hub. Check the
/// original owner again only before a write whose first byte has not left.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct Fence {
    owner: Option<Owner>,
    cycle: Option<i32>,
}
impl Fence {
    #[cfg(test)]
    pub(crate) fn for_test() -> Self {
        Self {
            owner: Some(Owner(0, 0, 0)),
            cycle: None,
        }
    }

    pub(crate) fn capture(role: CallerRole) -> Self {
        Self {
            cycle: power_cycle(),
            owner: grant().map(|g| Owner::new(g, role)),
        }
    }

    pub(crate) fn current(self, role: CallerRole) -> bool {
        self.cycle == power_cycle()
            && self
                .owner
                .is_none_or(|owner| grant().map(|g| Owner::new(g, role)) == Some(owner))
    }
}

pub(crate) fn epoch() -> u32 {
    grant().map_or(0, |g| g.epoch)
}
pub(crate) fn climate(flags: u32, gen: u32) -> u32 {
    static SEQUENCE: AtomicU32 = AtomicU32::new(0);
    let Some(g) = grant() else { return 0 };
    let Some(ms) = clock_ms() else { return 0 };
    let e = Event {
        epoch: g.epoch,
        source: 9,
        seq: SEQUENCE.fetch_add(1, Ordering::Relaxed).wrapping_add(1),
        flags,
        ms,
        generation: u64::from(gen),
    };
    if d_common::hub::send_snapshot(&e.words()) {
        g.epoch
    } else {
        0
    }
}

fn query() -> io::Result<String> {
    request(QUERY, "hub v=1 ")
}

pub(crate) fn phone_layout() -> Option<u32> {
    grant()?;
    let answer = request(LAYOUT, "layout ").ok()?;
    let code = answer.strip_prefix("layout ")?.parse().ok()?;
    d_common::hub::phone_layout(code).then_some(code)
}

pub(crate) fn memory_action(action: &str) -> Option<String> {
    let command = match action {
        "arm" => memory::ARM,
        "status" => memory::SHOW,
        "clear" => memory::CLEAR,
        _ => return None,
    };
    grant()?;
    let result = request(command, "memory ").ok()?;
    Some(result.strip_prefix("memory ")?.into())
}

pub(crate) fn button_report() -> Option<String> {
    grant()?;
    request(BUTTONS, "buttons ").ok()
}

pub(crate) fn last_return() -> Option<String> {
    grant()?;
    let answer = request(TIMELINE, "timeline ").ok()?;
    let data = answer.strip_prefix("timeline ")?;
    (data.len() <= 128 && data.bytes().all(|c| c.is_ascii_digit() || b",x".contains(&c)))
        .then(|| data.to_owned())
}

fn request(command: &[u8; 4], prefix: &str) -> io::Result<String> {
    let mut stream = platform::local_reader(NAME)?;
    if path("/") == std::path::Path::new("/") && !platform::root_peer(&stream) {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    let fd = stream.as_raw_fd();
    stream.write_all(command)?;
    platform::wait(&mut [PollFd::new(fd, IN)], 70)?;
    let mut buf = [0; 768];
    let n = stream.read(&mut buf)?;
    let text = std::str::from_utf8(buf.get(..n).ok_or(io::ErrorKind::InvalidData)?).map_err(|_| io::ErrorKind::InvalidData)?;
    if !text.starts_with(prefix)
        || !text
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b" =,".contains(&b))
    {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(text.into())
}

/// Keep theme and HUD receipts independent. The TBT source enum is reversed from PP.
fn observed() -> String {
    let mut s = String::new();
    for (name, tag, first, count) in [
        ("sys.danpung.main", "main", "1", 5),
        ("sys.danpung.cptheme", "theme", "v1", 6),
    ] {
        let Ok(raw) = prop::get(name) else { continue };
        let mut fields = raw.split(';');
        if fields.next() != Some(first) {
            continue;
        }
        let Some(vals) = fields
            .map(|v| v.parse::<i64>().ok())
            .collect::<Option<Vec<_>>>()
        else {
            continue;
        };
        if vals.len() != count {
            continue;
        }
        use std::fmt::Write;
        match vals.as_slice() {
            [role, _, _, ms, active]
                if tag == "main"
                    && matches!(role, 1 | 2)
                    && matches!(active, 0 | 1)
                    && *ms >= 0 =>
            {
                let _ = write!(s, " tbt={role},{active},{ms}");
            }
            [_, state, why, at, _, _]
                if tag == "theme" && (0..=5).contains(state) && (0..=99).contains(why) =>
            {
                let _ = write!(s, " theme={state},{why},{at}");
            }
            _ => {}
        }
    }
    s
}
pub(crate) fn summary(out: &mut String) {
    if grant().is_none() {
        return;
    }
    if let Ok(report) = query() {
        out.push_str(&report);
        out.push_str(&observed());
        out.push('\n');
    }
}
pub(crate) fn run(args: &[String]) -> i32 {
    if args == ["status"] {
        if let Ok(report) = query() {
            replyln!("{report}{}", observed());
            return 0;
        }
        return 1;
    }
    if args == ["serve"] && !disabled() {
        return if serve().is_ok() { 0 } else { 1 };
    }
    64
}

#[cfg(test)]
mod tests {
    use super::*;
    fn event(source: u32, seq: u32, generation: u64, flags: u32) -> Event {
        Event {
            epoch: 91,
            source,
            seq,
            flags,
            ms: 100,
            generation,
        }
    }
    #[test]
    fn station_survives_foreground_and_audio_but_not_session_replacement() {
        for role in [2, 3] {
            let mut h = Coordinator::new(91, false);
            assert!(h.apply(event(role,1,44,17),40,200,100));
            let snapshot = session_scope(h.grant);
            let now = Instant::now();
            assert_eq!(h.station_timeout(now), None);
            h.station = Some((now + Duration::from_secs(120), snapshot));
            for (seq, flags) in [(2,19),(3,23),(4,31),(5,17)] {
                assert!(h.apply(event(role,seq,44,flags),40,200,100));
                assert_eq!(session_scope(h.grant), snapshot);
            }
            // PP display and selection reports cannot change the identity of
            // an already connected GPM or DiPO session on their own.
            assert!(h.apply(event(1,1,23,17),50,300,100));
            assert_eq!(h.station_timeout(now + Duration::from_secs(10)), Some(110000));
            assert!(h.apply(event(role,6,45,17),40,200,100));
            assert_ne!(session_scope(h.grant), snapshot);
            let before = session_scope(h.grant);
            h.power(true);
            assert_ne!(session_scope(h.grant), before);
        }
    }

    #[test]
    fn selection_is_visible_immediately_even_on_a_coarser_receiver_clock() {
        for received in [0u32, 5_432, u32::MAX - 5] {
            for ahead in [0, 1, 9, 10, 19, 20, 21] {
                let mut h = Coordinator::new(91, false);
                let mut e = event(1, 1, 23, 17);
                e.ms = received.wrapping_add(ahead);
                assert_eq!(h.apply(e, 40, 200, received), ahead <= 20);
                if ahead > 20 {
                    assert_eq!(h.grant.target, 0);
                    continue;
                }
                assert!(
                    h.report(received).contains("target=1 "),
                    "{received} + {ahead}"
                );
                assert!(!h.grant.permits(2, received));
                assert!(h.grant.permits(1, received));
                e.seq += 1;
                e.ms = received.wrapping_add(500);
                assert!(h.apply(e, 40, 200, e.ms));
                assert!(!h.grant.permits(2, received.wrapping_add(INTENT_MS - 1)));
                assert!(h.grant.permits(2, received.wrapping_add(INTENT_MS)));
            }
            // A genuinely delayed publication never acquires a fresh ten seconds.
            let mut h = Coordinator::new(91, false);
            let mut e = event(1, 1, 24, 18);
            e.ms = received.wrapping_sub(AGE_MS);
            assert!(h.apply(e, 41, 201, received));
            assert_eq!(h.grant.until, e.ms.wrapping_add(INTENT_MS));
        }
    }

    #[test]
    fn pending_log_notice_follows_accepted_starts_only() {
        let mut h=Coordinator::new(91,false);
        let mut accepted=|e:Event| {
            let notify=h.projection_start(e,20,300);
            h.apply(e,20,300,100) && notify
        };
        for role in [2,3] {
            assert!(accepted(event(role,1,10,1|16)));
            assert!(!accepted(event(role,2,10,1|16|2)));
            assert!(!accepted(event(role,3,10,1|32|4)));
            assert!(!accepted(event(role,1,11,1|32)));
            assert!(!accepted(event(role,4,10,0)));
            assert!(accepted(event(role,5,11,1|16)));
            assert!(accepted(event(role,6,12,1|16)));
        }
        assert!(!accepted(event(1,1,1,1|16)));
        assert!(!accepted(event(4,1,1,1)));
    }

    #[test]
    fn wired_carplay_reactivation_retires_tasks_without_repeating_the_notice() {
        let mut h = Coordinator::new(91, false);
        assert!(h.apply(event(3, 1, 10, 33), 20, 300, 100));
        let old = h.grant.cp;
        let again = event(3, 2, 11, 33);
        assert!(!h.projection_start(again, 20, 300));
        assert!(h.projection_start(again, 24, 304));
        assert!(h.apply(again, 20, 300, 100));
        assert_ne!(h.grant.cp, old);
        // A missed inactive snapshot must not suppress the next connection.
        assert!(h.projection_start(event(3, 4, 13, 33), 20, 300));
        assert!(h.projection_start(event(3, 3, 12, 17), 20, 300));
    }

    #[test]
    fn overlap_cancels_only_prior_writes() {
        let mut h = Coordinator::new(91, false);
        let put = |h: &mut Coordinator, e| assert!(h.apply(e, 20, 300, 100));
        put(&mut h, event(1, 1, 1, 1 | 16));
        put(&mut h, event(2, 1, 7, 1 | 16));
        put(&mut h, event(3, 1, 4, 1 | 16));
        let aa = Owner::new(h.grant, CallerRole::Aa);
        let cp = Owner::new(h.grant, CallerRole::Cp);
        assert!(h.grant.permits(1, 100));
        assert!(!h.grant.permits(2, 100));
        for role in 4..=7 {
            put(&mut h, event(role, 1, 7, 3));
            put(&mut h, event(role, 2, 8, 2));
        }
        put(&mut h, event(3, 2, 4, 1 | 2 | 4 | 16));
        put(&mut h, event(9, 1, 1, 1 | 2 | 4 | 16));
        assert_eq!(aa, Owner::new(h.grant, CallerRole::Aa));
        assert_eq!(cp, Owner::new(h.grant, CallerRole::Cp));
        put(&mut h, event(3, 3, 5, 1 | 16));
        assert_ne!(cp, Owner::new(h.grant, CallerRole::Cp));
        assert_eq!(aa, Owner::new(h.grant, CallerRole::Aa));
        put(&mut h, event(1, 2, 2, 2 | 16));
        assert_ne!(aa, Owner::new(h.grant, CallerRole::Aa));
        assert!(h.grant.permits(2, 100));
        assert!(!h.grant.permits(1, 100));
        assert!(h.grant.permits(1, 10_100));
        put(&mut h, event(1, 3, 2, 0));
        assert!(h.grant.permits(1, 101));
    }
    #[test]
    fn replacement_power_and_missed_revisions() {
        let mut h = Coordinator::new(91, false);
        let a = event(1, 1, 1, 17);
        assert!(h.apply(a, 1, 3, 100));
        assert!(!h.apply(a, 1, 3, 100));
        assert!(h.apply(event(1, 4, 2, 18), 1, 3, 100));
        assert_eq!(h.gaps, 2);
        assert_eq!(h.grant.target, 2);
        assert!(!h.apply(event(1, 3, 1, 17), 1, 3, 100));
        assert!(h.apply(a, 2, 4, 100));
        assert!(!h.apply(event(1, 7, 3, 18), 1, 3, 100));
        assert!(!h.apply(event(1, 5, 3, 18), 2, 4, 2101));
        let before = h.grant;
        h.power(true);
        assert_ne!(h.grant.epoch, before.epoch);
        assert_eq!(h.grant.target, 0);
        assert!(!h.apply(a, 2, 4, 100));
        assert!(!h.apply(
            Event {
                epoch: h.grant.epoch,
                ..a
            },
            2,
            4,
            100
        ));
        h.power(false);
        assert!(h.apply(
            Event {
                epoch: h.grant.epoch,
                ..a
            },
            2,
            4,
            100
        ));
        assert_eq!(h.grant.target, 1);
    }
    #[test]
    fn grant_retry_stops_waking_and_can_recover_on_activity() {
        let now = Instant::now();
        let initial = Grant {
            epoch: 33,
            ..Grant::default()
        };
        let first = Grant {
            target: 1,
            ..initial
        };
        let mut p = Publisher::published(initial);
        p.flush(initial, now, |_| panic!("already current"));
        p.flush(first, now, |_| false);
        let retry = p.due.unwrap();
        assert_eq!(retry - now, Duration::from_millis(50));
        p.flush(first, now, |_| panic!("not due"));
        p.flush(first, retry, |_| false);
        let last = p.due.unwrap();
        assert_eq!(last - retry, Duration::from_millis(200));
        p.flush(first, last, |_| false);
        assert_eq!(p.due, None);
        p.flush(first, last + Duration::from_secs(1), |value| value == first);
        assert_eq!(p.failures, 0);
        p.flush(first, last + Duration::from_secs(2), |_| {
            panic!("already repaired")
        });
    }

    #[test]
    fn newer_grant_always_supersedes_a_delayed_publication() {
        let now = Instant::now();
        let initial = Grant {
            epoch: 7,
            ..Grant::default()
        };
        let first = Grant {
            target: 2,
            ..initial
        };
        let mut p = Publisher::published(initial);
        p.flush(first, now, |_| false);
        let retry = p.due.unwrap();
        // A lost response could mean the first write did land. Publish even
        // if the latest desired grant is identical to the last confirmed one.
        p.flush(initial, now, |value| value == initial);
        assert_eq!(p.failures, 0);
        assert_eq!(p.due, None);
        p.flush(initial, retry, |_| panic!("must not restore stale grant"));
    }

    #[test]
    fn power_cycle_without_stop_snapshot() {
        let mut hub = Coordinator::new(91, false);
        assert!(hub.apply(event(1, 1, 1, 17), 1, 3, 100));
        hub.observe_power(false, Some(1));
        assert_eq!(hub.grant.target, 0);
        assert_eq!(hub.grant.epoch, 92);
        hub.observe_power(false, None);
        hub.observe_power(false, Some(1));
        assert_eq!(hub.grant.epoch, 92);
        hub.observe_power(true, Some(1));
        hub.observe_power(true, Some(2));
        assert_eq!(hub.grant.epoch, 93);
        hub.observe_power(false, Some(2));
        assert_eq!(hub.grant.epoch, 94);
    }
    #[test]
    fn declaration_evidence_is_diagnostic_only_and_follows_the_owner() {
        let mut h = Coordinator::new(91, false);
        let initial = h.grant;
        for (seq, flags) in [39, 256 + 240, 512 + 39, 768 + 39, 1024 + 240].into_iter().enumerate() {
            assert!(h.apply(event(10, seq as u32 + 1, 0, flags), 7, 1, 100));
            assert_eq!(h.grant, initial);
            assert_eq!(h.phone_selection(), flags);
        }
        assert!(!h.apply(event(10, 6, 0, 768 + 240), 7, 1, 100));
        assert!(!h.apply(event(10, 6, 0, 1024 + 250), 7, 1, 100));
        assert!(!h.apply(event(10, 6, 0, 1280 + 240), 7, 1, 100));
        assert!(!h.apply(event(10, 6, 1, 39), 7, 1, 100));
        assert!(h.apply(event(1, 1, 1, 0), 8, 2, 100));
        assert_eq!(h.phone_selection(), 0);
        assert!(h.apply(event(10, 1, 0, 295), 8, 2, 100));
        h.power(true);
        assert_eq!(h.phone_selection(), 0);
    }

    #[test]
    fn climate_observations_belong_to_one_live_process_and_never_grant_access() {
        let mut h = Coordinator::new(91, false);
        let before = h.grant;
        let mut sample = event(13, 1, (3 << 22) | 1, 3);
        assert!(h.apply(sample, 7, 1, 100));
        assert_eq!(h.grant, before);
        assert_eq!(h.button_report(100), "buttons");
        assert!(h.apply(event(2, 1, 1, 17), 7, 1, 100));
        assert_eq!(h.button_report(200), "buttons 2,3,12582913,100");
        sample.seq = 2;
        sample.generation = 4;
        assert!(!h.apply(sample, 7, 1, 100));
        assert!(h.apply(event(14, 1, 1, 1), 9, 2, 100));
        assert!(h.apply(event(3, 1, 1, 17), 10, 3, 100));
        assert_eq!(h.button_report(200), "buttons 2,3,12582913,100");
        assert!(h.apply(event(2, 2, 2, 0), 7, 1, 100));
        assert_eq!(h.button_report(200), "buttons");
        assert!(h.apply(event(2, 3, 3, 33), 7, 1, 100));
        assert_eq!(h.button_report(200), "buttons");
    }

    #[test]
    fn new_session_cannot_inherit_climate_readings_after_a_missed_stop() {
        for source in [2, 3] {
            let mut h = Coordinator::new(91, false);
            assert!(h.apply(event(source, 1, 7, 17), 7, 1, 100));
            assert!(h.apply(event(source + 11, 1, (3 << 22) | 1, 3), 7, 1, 100));
            assert_ne!(h.button_report(100), "buttons");
            assert!(h.apply(event(source, 2, 7, 19), 7, 1, 100));
            assert_ne!(h.button_report(100), "buttons");
            assert!(h.apply(event(source, 3, 8, 17), 7, 1, 100));
            assert_eq!(h.button_report(100), "buttons");
            assert!(!h.apply(event(source + 11, 1, (3 << 22) | 1, 3), 7, 1, 100));
            let mut delayed = event(source + 11, 2, (1 << 22) | 1, 1);
            delayed.ms = 99;
            assert!(!h.apply(delayed, 7, 1, 100));
            assert!(h.apply(event(source + 11, 2, (1 << 22) | 1, 1), 7, 1, 100));
            assert_eq!(h.button_report(110), format!("buttons {source},1,4194305,10"));
        }
    }
    #[test]
    fn a_second_attempt_can_observe_the_same_spp_marker_without_a_screen_change() {
        let mut h = Coordinator::new(91, false);
        for n in 1u32..=2 {
            assert!(h.apply(event(11, n, 0, 1), 5, 1, 100));
            assert!(h.apply(event(2, n * 2, n.into(), 17), 5, 1, 100));
            assert!(h.trace.report().starts_with("timeline 2,1,0,0,0,0,1,0,"), "{n}");
            assert!(h.apply(event(2, n * 2 + 1, n.into(), 0), 5, 1, 100));
        }
    }
    #[test]
    fn malformed_and_wrap() {
        let mut h = Coordinator::new(91, false);
        for e in [
            event(0, 1, 1, 0),
            event(1, 1, 1, 3),
            event(3, 1, 1, 48),
            event(4, 1, 1, 5),
            event(99, 1, 1, 1),
        ] {
            assert!(!h.apply(e, 7, 1, 100));
        }
        assert!(h.apply(event(2, u32::MAX, 1, 0), 7, 1, 100));
        assert!(h.apply(event(2, 0, 2, 1), 7, 1, 100));
        assert!(!h.apply(event(2, u32::MAX, 1, 0), 7, 1, 100));
        assert_eq!(Grant::parse(encode(h.grant).as_bytes()), Some(h.grant));
    }
}
