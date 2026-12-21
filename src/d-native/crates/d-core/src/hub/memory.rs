// SPDX-License-Identifier: GPL-3.0-or-later
//! Explicit developer trial. Only the GPM or DiPO process that just passed
//! the session identity check is eligible. No PID, path or arbitrary process
//! argument is accepted. Anonymous heap/BSS and other apps are outside scope.

use super::{Cred, Event, Identities, AA, CP};
use std::fmt::Write as _;
use std::fs;
use std::io::{BufRead, BufReader, Read};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

const NAMES: [&str; 4] = [
    "libDAA.so",
    "libDCarPlay.so",
    "libDLanes.so",
    "libDWireless.so",
];
const MAX_BYTES: u64 = 4 * 1024 * 1024;
const SETTLE: Duration = Duration::from_secs(2);
pub(super) const ARM: &[u8; 4] = b"DMM1";
pub(super) const SHOW: &[u8; 4] = b"DMM2";
pub(super) const CLEAR: &[u8; 4] = b"DMM3";

#[derive(Clone, Copy, Default, Debug, PartialEq)]
struct Usage {
    rss: u32,
    shared: u32,
    private: u32,
    pss: u32,
}

impl Usage {
    fn add(&mut self, row: Self) -> Option<()> {
        self.rss = self.rss.checked_add(row.rss)?;
        self.shared = self.shared.checked_add(row.shared)?;
        self.private = self.private.checked_add(row.private)?;
        self.pss = self.pss.checked_add(row.pss)?;
        Some(())
    }
}

#[derive(Default)]
struct Region {
    seen: u8,
    usage: Usage,
}

impl Region {
    fn metric(&mut self, key: &str, mut fields: std::str::SplitAsciiWhitespace<'_>) -> Option<()> {
        let (mask, count) = match key {
            "Rss:" => (1, &mut self.usage.rss),
            "Pss:" => (2, &mut self.usage.pss),
            "Shared_Clean:" => (4, &mut self.usage.shared),
            "Shared_Dirty:" => (8, &mut self.usage.shared),
            "Private_Clean:" => (16, &mut self.usage.private),
            "Private_Dirty:" => (32, &mut self.usage.private),
            _ => return Some(()),
        };
        if self.seen & mask != 0 {
            return None;
        }
        let amount = fields.next()?.parse::<u32>().ok()?;
        if fields.next()? != "kB" || fields.next().is_some() {
            return None;
        }
        *count = count.checked_add(amount)?;
        self.seen |= mask;
        Some(())
    }

    fn finish(self) -> Option<Usage> {
        let u = self.usage;
        (self.seen == 63 && u.shared.checked_add(u.private)? == u.rss && u.pss <= u.rss)
            .then_some(u)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Mapping {
    major: u64,
    minor: u64,
    inode: u64,
}

fn identity(name: &str) -> Option<Mapping> {
    let file = crate::path("/system/lib").join(name);
    let meta = file.symlink_metadata().ok()?;
    if !meta.is_file() || meta.ino() == 0 {
        return None;
    }
    let dev = meta.dev();
    Some(Mapping {
        major: ((dev >> 8) & 0xfff) | ((dev >> 32) & 0xffff_f000),
        minor: (dev & 0xff) | ((dev >> 12) & 0xffff_ff00),
        inode: meta.ino(),
    })
}

#[derive(Default, Debug)]
struct Sample {
    by_library: [Option<Usage>; 4],
    cost_ms: u32,
    at_ms: u32,
}

impl Sample {
    fn finish(&mut self, region: &mut Option<(usize, Region)>) -> Option<()> {
        if let Some((index, item)) = region.take() {
            self.by_library
                .get_mut(index)?
                .get_or_insert_with(Usage::default)
                .add(item.finish()?)?;
        }
        Some(())
    }
}

/// Bound both the total read and an individual line. New kernel metrics may
/// appear in any order. Partial pages and incomplete accounting are unknown.
fn parse(input: impl Read, expected: &[Option<Mapping>; 4]) -> Option<Sample> {
    let mut data = BufReader::with_capacity(8192, input.take(MAX_BYTES + 1));
    let mut line = Vec::with_capacity(256);
    let mut size = 0;
    let mut sample = Sample::default();
    let mut region: Option<(usize, Region)> = None;
    loop {
        line.clear();
        let bytes = data.by_ref().take(4096).read_until(b'\n', &mut line).ok()?;
        if bytes == 0 {
            break;
        }
        size += bytes as u64;
        if size > MAX_BYTES || line.last() != Some(&b'\n') {
            return None;
        }
        let mut fields = std::str::from_utf8(&line).ok()?.split_ascii_whitespace();
        let key = fields.next()?;
        if key.ends_with(':') {
            if let Some((_, r)) = region.as_mut() {
                r.metric(key, fields)?;
            }
            continue;
        }
        let (lo, hi) = key.split_once('-')?;
        if u64::from_str_radix(lo, 16).ok()? >= u64::from_str_radix(hi, 16).ok()? {
            return None;
        }
        sample.finish(&mut region)?;
        let _permissions = fields.next()?;
        let _offset = fields.next()?;
        let device = fields.next()?;
        let inode = fields.next()?;
        let Some(path) = fields.next() else { continue };
        let Some(index) = NAMES
            .iter()
            .position(|&name| path.rsplit('/').next() == Some(name))
        else {
            continue;
        };
        if fields.next().is_some() || !path.starts_with('/') {
            continue;
        }
        let (major, minor) = device.split_once(':')?;
        let id = Mapping {
            major: u64::from_str_radix(major, 16).ok()?,
            minor: u64::from_str_radix(minor, 16).ok()?,
            inode: inode.parse().ok()?,
        };
        // Bind mounts may have different names. A basename alone is never enough.
        if expected.get(index).copied().flatten() == Some(id) {
            region = Some((index, Region::default()));
        }
    }
    sample.finish(&mut region)?;
    sample
        .by_library
        .iter()
        .any(Option::is_some)
        .then_some(sample)
}

#[derive(Clone, Copy)]
struct Ticket {
    session: Instant,
    cred: Cred,
    start: u64,
    role: u32,
    epoch: u32,
    cycle: Option<i32>,
}

fn measure(ticket: Ticket) -> Option<Sample> {
    let ids = Identities::new();
    let package = match ticket.role {
        2 => AA,
        3 => CP,
        _ => return None,
    };
    let valid = || {
        crate::ctl::dev_on()
            && !super::disabled()
            && super::power_state() != Some(true)
            && super::power_cycle() == ticket.cycle
            && super::epoch() == ticket.epoch
            && ids.verify_app(ticket.cred, package).ok() == Some(ticket.start)
    };
    if !valid() {
        return None;
    }
    let expected = NAMES.map(identity);
    let mut opts = fs::OpenOptions::new();
    opts.read(true).custom_flags(crate::ctl::NOFOLLOW);
    let file = opts.open(ids.smaps(ticket.cred.pid)).ok()?;
    if !file.metadata().ok()?.is_file() {
        return None;
    }
    let start = Instant::now();
    let mut sample = parse(file, &expected)?;
    sample.cost_ms = u32::try_from(start.elapsed().as_millis()).ok()?;
    sample.at_ms = u32::try_from(start.checked_duration_since(ticket.session)?.as_millis()).ok()?;
    (valid() && expected == NAMES.map(identity)).then_some(sample)
}

#[derive(Default)]
struct Observation {
    foreground_ms: Option<u32>,
    sample: Option<Sample>,
}

#[derive(Default)]
pub(super) struct Trial {
    count: u8,
    role: u32,
    link: u32,
    live: bool,
    aborted: bool,
    pending: Option<Ticket>,
    worker: Option<JoinHandle<Option<Sample>>>,
    first: Observation,
    last: Observation,
}

impl Trial {
    pub(super) fn wait(&self, now: Instant) -> Option<i32> {
        let due = self.pending?.session.checked_add(SETTLE)?;
        Some(due.saturating_duration_since(now).as_millis().min(2000) as i32)
    }

    fn record(&mut self) -> Option<&mut Observation> {
        match self.count {
            1 => Some(&mut self.first),
            3 => Some(&mut self.last),
            _ => None,
        }
    }

    fn collect(&mut self) {
        if self.worker.as_ref().is_some_and(JoinHandle::is_finished) {
            let data = self
                .worker
                .take()
                .and_then(|task| task.join().ok().flatten());
            if let Some(point) = self.record() {
                point.sample = data;
            }
        }
    }

    pub(super) fn tick(&mut self, now: Instant) {
        self.collect();
        if self.wait(now) != Some(0) {
            return;
        }
        let Some(ticket) = self.pending.take() else {
            return;
        };
        if !self.live || self.aborted {
            return;
        }
        // Never read procfs on the connection or Binder event loop.
        self.worker = std::thread::Builder::new()
            .name("dp-mem".into())
            .stack_size(128 * 1024)
            .spawn(move || measure(ticket))
            .ok();
    }

    pub(super) fn observe(
        &mut self,
        event: Event,
        begin: bool,
        cred: Cred,
        start: u64,
        cycle: Option<i32>,
        foreground: Option<u32>,
    ) {
        if self.aborted {
            return;
        }
        self.collect();
        if matches!(event.source, 2 | 3) && event.source == self.role && event.flags & 1 == 0 {
            // A session that ends before the sample is never measured against a later process.
            self.pending = None;
            self.worker = None;
            self.live = false;
            return;
        }
        if begin && self.count < 3 {
            let link = event.flags & 48;
            if self.live
                || !matches!(link, 16 | 32)
                || self.count > 0 && (self.role != event.source || self.link != link)
            {
                self.pending = None;
                self.worker = None;
                self.aborted = true;
                return;
            }
            self.role = event.source;
            self.link = link;
            self.live = true;
            self.count += 1;
            if self.count != 2 {
                self.pending = Some(Ticket {
                    session: Instant::now(),
                    cred,
                    start,
                    role: event.source,
                    epoch: event.epoch,
                    cycle,
                });
            }
        } else if begin && self.count == 3 {
            self.live = false;
            self.pending = None;
            self.worker = None;
        }
        if self.live && (event.source == self.role || event.source == self.role + 9) {
            if let (Some(point), Some(ms)) = (self.record(), foreground) {
                point.foreground_ms.get_or_insert(ms);
            }
        }
    }

    pub(super) fn report(&mut self) -> String {
        self.collect();
        let status = if self.aborted {
            "changed"
        } else if self.pending.is_some() || self.worker.is_some() {
            "sampling"
        } else if self.count < 3 {
            "waiting"
        } else if self.first.sample.is_none() || self.last.sample.is_none() {
            "partial"
        } else {
            "done"
        };
        let mut msg = format!("memory {status},{},{},{}", self.count, self.role, self.link);
        for point in [&self.first, &self.last] {
            let front = point
                .foreground_ms
                .map_or_else(|| "x".into(), |n| n.to_string());
            if let Some(sample) = &point.sample {
                let _ = write!(msg, " {front},{},{}", sample.at_ms, sample.cost_ms);
                for lib in &sample.by_library {
                    if let Some(u) = lib {
                        let _ = write!(msg, " {},{},{},{}", u.rss, u.shared, u.private, u.pss);
                    } else {
                        msg.push_str(" x");
                    }
                }
            } else {
                let _ = write!(msg, " {front},x,x x x x x");
            }
        }
        msg
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const HEADER: &str = "1000-2000 r-xp 00000000 b3:05 123 /system/lib/libDAA.so\n";
    const PAGE: &str = "Size: 16 kB\nRss: 12 kB\nPss: 8 kB\nShared_Clean: 4 kB\nShared_Dirty: 4 kB\nPrivate_Clean: 4 kB\nPrivate_Dirty: 0 kB\nVmFlags: rd ex mr\n";

    #[test]
    fn exact_mappings_only_and_distinct_counters() {
        let ids = [
            Some(Mapping {
                major: 0xb3,
                minor: 5,
                inode: 123,
            }),
            None,
            None,
            None,
        ];
        let content = format!(
            "{HEADER}{PAGE}{}{}{}{}",
            HEADER.replace("123", "124"),
            PAGE,
            HEADER
                .replace("1000-2000", "3000-4000")
                .replace("/system/lib/", "/data/nemesis/livepatch/out/system/lib/"),
            PAGE
        );
        let Some(result) = parse(content.as_bytes(), &ids) else {
            unreachable!()
        };
        assert_eq!(
            result.by_library,
            [
                Some(Usage {
                    rss: 24,
                    shared: 16,
                    private: 8,
                    pss: 16
                }),
                None,
                None,
                None
            ]
        );
        let good = format!("{HEADER}{PAGE}");
        for bad in [
            good.replace("Pss: 8 kB\n", ""),
            good.replace("Pss: 8 kB", "Pss: 8 kB\nPss: 8 kB"),
            good.replace("Rss: 12", "Rss: 4"),
            good.replace("Private_Clean: 4", "Private_Clean: 4294967295"),
            good.replace("b3:05", "b3:06"),
            good.replace("libDAA.so", "libDAA.so (deleted)"),
            good.replace("libDAA.so", "libDAA.so.bak"),
            good.trim_end().to_string(),
            "z".repeat(4096),
        ] {
            assert!(parse(bad.as_bytes(), &ids).is_none());
        }
    }

    fn session(t: &mut Trial, source: u32, flags: u32, begin: bool, delay: Option<u32>) {
        let e = Event {
            source,
            flags,
            epoch: 42,
            generation: 0,
            seq: 1,
            ms: 10,
        };
        t.observe(e, begin, Cred::default(), 8, Some(1), delay);
    }

    #[test]
    fn no_reads_before_consent_or_on_second_session() {
        let mut hub = super::super::Coordinator::new(7, false);
        assert!(hub.trial.is_none());
        let mut t = Trial::default();
        assert!(t.report().starts_with("memory waiting,0,0,0"));
        session(&mut t, 2, 17, true, None);
        assert!(t.pending.is_some());
        session(&mut t, 2, 19, false, Some(220));
        assert_eq!(t.first.foreground_ms, Some(220));
        session(&mut t, 2, 0, false, None);
        session(&mut t, 2, 17, true, None);
        assert!(t.pending.is_none());
        session(&mut t, 2, 0, false, None);
        session(&mut t, 2, 17, true, None);
        assert!(t.pending.is_some());
        assert!(t.report().starts_with("memory sampling,3,2,16"));
        session(&mut t, 2, 0, false, None);
        assert!(t.report().starts_with("memory partial,3,2,16"));
        hub.trial = Some(Box::new(t));
        hub.power(true);
        assert!(hub.trial.is_none());
    }

    #[test]
    fn no_comparison_across_transport_protocol_or_lost_end() {
        for (source, flag, stop) in [(2, 33, true), (3, 17, true), (2, 17, false)] {
            let mut t = Trial::default();
            session(&mut t, 2, 17, true, None);
            if stop {
                session(&mut t, 2, 0, false, None);
            }
            session(&mut t, source, flag, true, None);
            assert!(t.report().starts_with("memory changed"));
            assert!(t.pending.is_none());
        }
    }
}
