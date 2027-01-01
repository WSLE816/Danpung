// SPDX-License-Identifier: GPL-3.0-or-later
//! One recorder in the existing DHealth reader. Its normal path classifies
//! tags, copies bounded binary rows into RAM and looks for specific failures.
//! Only an incident starts the deferred filter and storage worker.
mod detect;
mod power;
pub(crate) use power::AaShutdown;
mod ring;
mod summary;
use crate::{
    ctl::collect::incidents,
    logd::{Replay, Route},
    sys::{
        logger::{Entry, RingId},
        tz::Zone,
    },
};
pub(crate) use detect::Cause;
use detect::Detector;
use ring::{Record, Ring, Window, WINDOW_MS};
use std::{
    collections::VecDeque,
    io,
    sync::{mpsc, Arc},
    thread,
    time::{Duration, Instant},
};
pub(crate) use summary::{cp_display, signal};
use summary::{Follow, Samples, FOLLOW_MS};

const ACTIVE: &str = "sys.danpung.recent";
const CLEARED: &str = "sys.danpung.errclear";
const FAMILIES: usize = 5;

pub(crate) fn running() -> bool {
    crate::prop::mapped(ACTIVE).is_ok_and(|v| v.as_deref() == Some("1"))
}

// A boot-local generation shared with the erase command. The directory
// lock serializes this transition with the final publication of a job.
pub(crate) fn revision() -> io::Result<u32> {
    match crate::prop::mapped(CLEARED)?.as_deref() {
        Some(v) if !v.is_empty() => v.parse().map_err(|_| io::ErrorKind::InvalidData.into()),
        _ => Ok(0),
    }
}

pub(crate) fn invalidate() -> io::Result<()> {
    let next = revision()?.wrapping_add(1).max(1);
    crate::prop::set(CLEARED, &next.to_string())
}

/// All texts of the car's own popup. A lost link has no known culprit, so it
/// is only named when nothing else is pending. Never blame Wi-Fi or a phone.
fn notice(ko: bool, count: usize, links: usize, carplay: usize) -> Option<&'static str> {
    // Only when full: the next record replaces one that was never saved.
    if count < incidents::LIMIT {
        return None;
    }
    if links == count && carplay != 0 {
        return Some(match (ko, carplay == links) {
            (true, true) => "CarPlay 연결이 끊긴 기록이 가득 찼어요. 정차 후 USB에 저장해 주세요.",
            (true, false) => "휴대전화 연결이 끊긴 기록이 가득 찼어요. 정차 후 USB에 저장해 주세요.",
            (false, true) => "CarPlay disconnection log is full. When parked, export it to USB.",
            (false, false) => "Phone disconnection log is full. When parked, export it to USB.",
        });
    }
    Some(match (ko, links == count) {
        (true, true) => "Android Auto 연결이 끊긴 기록이 가득 찼어요. 정차 후 USB에 저장해 주세요.",
        (false, true) => "Android Auto disconnection log is full. When parked, export it to USB.",
        (true, false) => "단풍 오류 기록이 가득 찼어요. 정차 후 USB에 저장해 개발자에게 보내 주세요.",
        (false, false) => {
            "Danpung error log is full. When parked, export to USB and send it to the developer."
        }
    })
}

/// The manager stores its own UI preference. The OEM overlay follows the
/// head unit language, which also works before the manager is first opened.
pub(crate) fn remind() {
    crate::sys::toast_when(|| {
        if !enabled() || crate::hub::power_state() == Some(true) {
            return None;
        }
        let (count, links, carplay) = incidents::pending_kinds();
        let lang = ["persist.sys.language", "ro.product.locale.language"]
            .into_iter()
            .filter_map(|name| crate::prop::get(name).ok())
            .find(|s| !s.trim().is_empty());
        let ko = lang
            .as_ref()
            .is_none_or(|s| s.trim().eq_ignore_ascii_case("ko"));
        notice(ko, count, links, carplay).map(str::to_owned)
    });
}

fn log_block() -> std::path::PathBuf {
    crate::path("/data/nemesis/danpung-control/DLogd.off")
}

fn enabled() -> bool {
    monitor_allowed() && !crate::hooks::exists(&log_block())
}

pub(crate) fn monitor_allowed() -> bool {
    let control = crate::path("/data/nemesis/danpung-control");
    ["D.off", "D.off.safemode", "DCore.off", "DHealth.off"]
        .iter()
        .all(|name| !crate::hooks::exists(&control.join(name)))
}

pub(crate) fn stop_producers() {
    let _ = crate::prop::write(ACTIVE, "0");
}

#[derive(Default)]
struct Admission {
    main: bool,
    system: bool,
}

impl Admission {
    fn live(&mut self, entry: Entry<'_>, token: &str) -> bool {
        let (fresh, tag) = match entry.ring {
            RingId::Main => (&mut self.main, b"DanpungNativeEpoch".as_slice()),
            RingId::System => (&mut self.system, b"DanpungErrorEpoch".as_slice()),
        };
        if entry.tag == tag {
            *fresh |= entry.pid as u32 == std::process::id()
                && entry.priority == 4
                && entry.message == token.as_bytes();
            return false;
        }
        *fresh && entry.tag != b"DanpungLogEpoch"
    }
}

#[derive(Default)]
struct Cooldown {
    aa: Option<u32>,
    link: Option<u32>,
    cp: Option<u32>,
    crash: Option<u32>,
    audio: Option<u32>,
}

impl Cooldown {
    fn accept(&mut self, at: u32, cause: Cause) -> bool {
        // Coalesce evidence from the same episode, not a later failure
        // after a switch to another projection or a native crash.
        let open = |last: Option<u32>| last.is_some_and(|ms| at.wrapping_sub(ms) < WINDOW_MS);
        let last = match cause {
            Cause::PcmXrun(_) => &mut self.audio,
            // A lost link joins an AA error that came first. The error behind
            // a lost link is never hidden in the record with the softer text.
            Cause::AaPing if open(self.aa) => return false,
            Cause::AaPing => &mut self.link,
            Cause::AaVideo(_)
            | Cause::AaCodec
            | Cause::AaGuard
            | Cause::AaListen
            | Cause::AaController => &mut self.aa,
            Cause::CpVideo
            | Cause::CpTimeout
            | Cause::CpFailed
            | Cause::CpTransport
            | Cause::CpAudio => &mut self.cp,
            Cause::ClimateBridge
            | Cause::NativeLoad(..)
            | Cause::NativeCrash(..)
            | Cause::JavaCrash(_)
            | Cause::NotResponding(_) => &mut self.crash,
        };
        if open(*last) {
            return false;
        }
        *last = Some(at);
        true
    }
}

struct Job {
    window: Window,
    reason: Cause,
    revision: u32,
    stamp: String,
    zone: Arc<Zone>,
    skipped: u32,
    follow: Arc<Follow>,
}

impl Job {
    fn save(self) -> io::Result<Option<Pending>> {
        if revision()? != self.revision {
            return Ok(None);
        }
        let mut replay = Replay::new();
        let mut signals = Samples::default();
        let mut oldest = 0;
        let mut frames = 0u32;
        for (at, row) in self.window.rows() {
            let age = self.window.at.wrapping_sub(at);
            oldest = oldest.max(age);
            frames = frames.saturating_add(1);
            match row {
                Record::Kernel(e) => {
                    if let Some(mark) = summary::sample(e.tag, e.message) {
                        signals.add(mark, age);
                    }
                    let mut result = Ok(());
                    Route::lines(e, |route, message, _| {
                        if result.is_ok() {
                            let line = Entry { message, ..e }.threadtime(&self.zone);
                            result = replay.feed(route, &line);
                        }
                    });
                    result?;
                }
                Record::Threadtime(line) => {
                    if let Some((route, tag, msg)) = crate::health::text_route(line) {
                        if let Some(mark) = summary::sample(tag, msg) {
                            signals.add(mark, age);
                        }
                        replay.feed(route, line)?;
                    }
                }
            }
        }
        let mut stops = String::new();
        replay.append_pre_stop(&mut stops);
        let rows = replay.finish()?;
        let (cause, component, signal) = self.reason.labels();
        let stamp = self.stamp;
        let boot_ms = self.window.at;
        let partial = u8::from(self.window.truncated);
        let mut meta = format!(
            "incident_version=1\ncause={cause}\ncomponent={component}\nsignal={signal}\n\
             trigger={stamp}\nboot_ms={boot_ms}\nwindow_ms={WINDOW_MS}\noldest_ms={oldest}\n\
             frames={frames}\nbuffer_truncated={partial}\noutput_dropped={}\n\
             detail_rate_dropped={}\nqueue_dropped={}\npost_window_ms={FOLLOW_MS}\n\
             summary_fields=count,first_ms,last_ms,max_gap_ms\n",
            rows.dropped, rows.rate_dropped, self.skipped,
        );
        if let Cause::PcmXrun(source) = self.reason {
            source.append(&mut meta);
        }
        signals.append(&mut meta, "pre");
        meta.push_str(&stops);
        if !enabled() {
            return Ok(None);
        }
        Ok(
            incidents::save(meta, rows, self.revision)?.map(|ticket| Pending {
                ticket,
                revision: self.revision,
                follow: self.follow,
            }),
        )
    }
}

struct Pending {
    ticket: incidents::Ticket,
    revision: u32,
    follow: Arc<Follow>,
}

impl Pending {
    fn finish(self) {
        if !enabled() {
            return;
        }
        if let Some(text) = self.follow.finish() {
            if let Err(e) = self.ticket.complete(self.revision, &text) {
                diagnostic!("DIncident follow-up failed: {}", e.kind());
            }
        }
    }
}

// Single worker, deadline only while a committed incident needs a follow-up.
// Never wait for a quiet 15 s before saving the next incident's initial file.
fn drain(rx: mpsc::Receiver<Job>) {
    let mut pending: VecDeque<Pending> = VecDeque::new();
    let span = Duration::from_millis(u64::from(FOLLOW_MS));
    loop {
        let job = if let Some(front) = pending.front() {
            let left = span.saturating_sub(front.follow.start.elapsed());
            if left.is_zero() {
                if let Some(item) = pending.pop_front() {
                    item.finish();
                }
                continue;
            }
            match rx.recv_timeout(left) {
                Ok(job) => job,
                Err(mpsc::RecvTimeoutError::Timeout) => continue,
                Err(mpsc::RecvTimeoutError::Disconnected) => break,
            }
        } else if let Ok(job) = rx.recv() {
            job
        } else {
            break;
        };
        match job.save() {
            Ok(Some(item)) => {
                // A reset can admit another burst; bound
                // outstanding metadata even across rapid power transitions.
                if pending.len() == FAMILIES {
                    if let Some(old) = pending.pop_front() {
                        old.finish();
                    }
                }
                pending.push_back(item);
            }
            Ok(None) => {}
            Err(e) => diagnostic!("DIncident write failed: {}", e.kind()),
        }
    }
    for item in pending {
        item.finish();
    }
}

struct Writer {
    tx: Option<mpsc::SyncSender<Job>>,
    handle: Option<thread::JoinHandle<()>>,
}

impl Writer {
    fn start() -> io::Result<Self> {
        // One immediately admitted trigger per family, even when a second
        // session fails before the new worker first gets scheduled.
        let (tx, rx) = mpsc::sync_channel::<Job>(FAMILIES);
        let handle = thread::Builder::new()
            .name("DIncident".into())
            .spawn(move || drain(rx))?;
        let _ = crate::sys::process::idle_writer(&handle);
        Ok(Self {
            tx: Some(tx),
            handle: Some(handle),
        })
    }
    fn send(&self, job: Job) -> bool {
        self.tx.as_ref().is_some_and(|tx| tx.try_send(job).is_ok())
    }
}

impl Drop for Writer {
    fn drop(&mut self) {
        // EOF in a replay or a controlled reader shutdown. Signal exits can
        // interrupt a write, which is why an uncommitted file is never a slot.
        self.tx.take();
        if let Some(handle) = self.handle.take() {
            let _ = handle.join();
        }
    }
}

pub(crate) struct Recorder {
    token: String,
    epoch: Admission,
    log_block: std::path::PathBuf,
    active: bool,
    zone: Arc<Zone>,
    origin: Instant,
    check: Option<u32>,
    revision: u32,
    parked: bool,
    cycle: Option<i32>,
    ring: Ring,
    detector: Detector,
    cooldown: Cooldown,
    writer: Option<Writer>,
    following: Vec<Arc<Follow>>,
    skipped: u32,
}

impl Recorder {
    pub(crate) fn new(token: &str, zone: Arc<Zone>) -> Self {
        incidents::recover();
        let log_block = log_block();
        Self {
            active: !crate::hooks::exists(&log_block),
            log_block,
            token: token.to_owned(),
            epoch: Admission::default(),
            zone,
            origin: Instant::now(),
            check: None,
            revision: 0,
            parked: false,
            cycle: None,
            ring: Ring::default(),
            detector: Detector::default(),
            cooldown: Cooldown::default(),
            writer: None,
            following: Vec::new(),
            skipped: 0,
        }
    }

    fn reset(&mut self) {
        self.ring = Ring::default();
        self.detector = Detector::default();
        self.cooldown = Cooldown::default();
        for follow in self.following.drain(..) {
            follow.stop();
        }
    }

    fn refresh_revision(&mut self) -> bool {
        match revision() {
            Ok(new) if new != self.revision => {
                self.reset();
                self.revision = new;
                true
            }
            Ok(_) => false,
            Err(_) => {
                self.reset();
                true
            }
        }
    }

    fn power(&mut self, now: u32) -> bool {
        if self.check.is_none_or(|t| now.wrapping_sub(t) >= 1_000) {
            self.check = Some(now);
            // DLogd can be toggled while health and the session coordinator
            // stay alive. Check the flag only on input, never on an idle timer.
            let active = !crate::hooks::exists(&self.log_block);
            if active != self.active {
                self.active = active;
                self.reset();
                self.publish_gate();
            }
            self.refresh_revision();
            let off =
                crate::prop::mapped("sys.danpung.accstop").is_ok_and(|v| v.as_deref() == Some("1"));
            let cycle = crate::prop::mapped("sys.danpung.accgen")
                .ok()
                .flatten()
                .and_then(|v| d_common::hub::cycle_value(v.as_bytes()));
            if off != self.parked || cycle.is_some() && self.cycle != cycle {
                self.reset();
            }
            self.parked = off;
            self.cycle = cycle.or(self.cycle);
        }
        self.active && !self.parked
    }

    fn publish_gate(&self) {
        if self.epoch.main {
            let _ = crate::prop::write(ACTIVE, if self.active { "1" } else { "0" });
        }
    }

    // Called from DHealth with the original binary entry or the older
    // threadtime fallback. Never wait for the writer or format ordinary rows.
    pub(crate) fn receive(
        &mut self,
        entry: Entry<'_>,
        text: Option<&[u8]>,
        admitted: bool,
        fault: Option<Cause>,
    ) {
        let started = self.epoch.main;
        let live = self.epoch.live(entry, &self.token);
        if !started && self.epoch.main {
            self.publish_gate();
        }
        if !admitted || !live {
            return;
        }
        // DLogd emits a bounded, typed marker for a measured PCM transition.
        // Do not widen the collector's logcat tag list or admit arbitrary rows.
        let candidate = Route::candidate(entry)
            || (entry.tag == b"DanpungPCM"
                && (4..=6).contains(&entry.priority)
                && crate::supervisor::Xrun::parse(entry.message.trim_ascii_end()).is_some());
        if !candidate && fault.is_none() {
            return;
        }
        let now =
            d_common::hub::boot_ms().unwrap_or_else(|| self.origin.elapsed().as_millis() as u32);
        if !self.power(now) {
            return;
        }
        // A backlog that drains quickly must not turn infrequent restarts
        // into a burst. Use millisecond timestamps from the original frame.
        let at = if text.is_some() {
            now
        } else {
            (entry.sec as u32)
                .wrapping_mul(1000)
                .wrapping_add(entry.nsec / 1_000_000)
        };
        let detect = |detector: &mut Detector| {
            fault.or_else(|| {
                detector.observe(entry.tag, entry.priority, entry.pid, entry.message, at)
            })
        };
        let mut issue = detect(&mut self.detector);
        // Deletion may have occurred inside the last 1 s power sample.
        // Re-evaluate a burst from an empty history and keep just this row.
        if issue.is_some() && self.refresh_revision() {
            issue = detect(&mut self.detector);
        }
        if issue.is_some_and(|cause| self.detector.after_power_off(cause, entry.pid, entry.message, at))
            && power::vehicle_off()
        {
            issue = None;
        }
        if candidate {
            self.ring
                .push(now, text.map_or(Record::Kernel(entry), Record::Threadtime));
        }
        if !self.following.is_empty() {
            self.following
                .retain(|f| now.wrapping_sub(f.origin) < FOLLOW_MS);
            let signal = summary::sample(entry.tag, entry.message);
            for follow in &self.following {
                follow.observe(now, signal, issue);
            }
        }
        let Some(reason) = issue else { return };
        if !self.cooldown.accept(now, reason) || crate::hub::power_state() == Some(true) {
            return;
        }
        let stamp = if let Some(line) = text {
            line.get(..18)
                .filter(|stamp| crate::logd::valid_stamp(stamp))
                .and_then(|stamp| std::str::from_utf8(stamp).ok())
                .unwrap_or("unknown")
                .to_owned()
        } else {
            let (day, time) = self.zone.stamp(entry.sec, entry.nsec);
            format!("{day} {time}")
        };
        let follow = Arc::new(Follow::new(now));
        let job = Job {
            window: self.ring.window(now),
            revision: self.revision,
            reason,
            stamp,
            zone: self.zone.clone(),
            skipped: self.skipped,
            follow: Arc::clone(&follow),
        };
        if self.writer.is_none() {
            self.writer = Writer::start().ok();
        }
        if self.writer.as_ref().is_some_and(|w| w.send(job)) {
            self.following.push(follow);
            self.skipped = 0;
        } else {
            self.skipped = self.skipped.saturating_add(1);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn replay_never_triggers_from_old_logcat_and_rings_advance_independently() {
        let mut state = Admission::default();
        let event = Entry {
            ring: RingId::Main,
            sec: 111,
            nsec: 0,
            pid: std::process::id() as i32,
            tid: 1,
            priority: 4,
            tag: b"GalReceiver",
            message: b"[VideoSink]playbackStart()",
        };
        let marker = Entry {
            tag: b"DanpungNativeEpoch",
            message: b"test",
            ..event
        };
        assert!(!state.live(event, "test"));
        for wrong in [
            Entry { pid: -1, ..marker },
            Entry {
                priority: 3,
                ..marker
            },
            Entry {
                message: b"old",
                ..marker
            },
        ] {
            assert!(!state.live(wrong, "test"));
            assert!(!state.live(event, "test"));
        }
        assert!(!state.live(marker, "test"));
        assert!(state.live(event, "test"));
        let sys = Entry {
            ring: RingId::System,
            ..event
        };
        assert!(!state.live(sys, "test"));
        assert!(!state.live(
            Entry {
                ring: RingId::System,
                tag: b"DanpungErrorEpoch",
                ..marker
            },
            "test"
        ));
        assert!(state.live(sys, "test"));
    }
    #[test]
    fn only_a_full_store_is_announced_and_only_lost_links_get_their_own_text() {
        for count in 0..20 {
            assert_eq!(notice(true, count, 0, 0), None, "{count}");
            assert_eq!(notice(true, count, count, 0), None, "{count}");
            assert_eq!(notice(true, count, count, count), None, "{count}");
        }
        assert!(notice(true, 20, 20, 20).unwrap().starts_with("CarPlay"));
        assert!(notice(true, 20, 20, 10).unwrap().starts_with("휴대전화"));
        assert!(notice(true, 20, 19, 19).unwrap().contains("오류"));
        for (ko, links, text) in [
            (true, 0, "단풍 오류 기록이 가득 찼어요. 정차 후 USB에 저장해 개발자에게 보내 주세요."),
            (true, 19, "단풍 오류 기록이 가득 찼어요. 정차 후 USB에 저장해 개발자에게 보내 주세요."),
            (true, 20, "Android Auto 연결이 끊긴 기록이 가득 찼어요. 정차 후 USB에 저장해 주세요."),
            (false, 19, "Danpung error log is full. When parked, export to USB and send it to the developer."),
            (false, 20, "Android Auto disconnection log is full. When parked, export it to USB."),
        ] {
            assert_eq!(notice(ko, 20, links, 0), Some(text));
        }
    }
    #[test]
    fn one_episode_per_family_without_losing_a_cross_switch_failure() {
        let mut cd = Cooldown::default();
        assert!(cd.accept(10, Cause::AaGuard));
        assert!(!cd.accept(30, Cause::AaVideo("play")));
        assert!(cd.accept(40, Cause::CpTimeout));
        assert!(cd.accept(50, Cause::JavaCrash("aa")));
        assert!(!cd.accept(60009, Cause::AaListen));
        assert!(cd.accept(60010, Cause::AaListen));
    }
    #[test]
    fn a_lost_link_never_hides_the_aa_error_behind_it() {
        let mut cd = Cooldown::default();
        assert!(cd.accept(0, Cause::AaPing));
        assert!(!cd.accept(5_000, Cause::AaPing));
        assert!(cd.accept(10_000, Cause::AaCodec));
        assert!(!cd.accept(20_000, Cause::AaVideo("play")));
        // The codec record is still open, although the first ping is not.
        assert!(!cd.accept(69_999, Cause::AaPing));
        assert!(cd.accept(70_000, Cause::AaPing));
        // The other order keeps one record for the whole episode.
        let mut cd = Cooldown::default();
        assert!(cd.accept(0, Cause::AaVideo("play")));
        assert!(!cd.accept(220, Cause::AaPing));
        assert!(!cd.accept(59_999, Cause::AaListen));
        assert!(cd.accept(60_000, Cause::AaPing));
        assert!(cd.accept(60_001, Cause::AaListen));
    }
}
