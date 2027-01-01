// SPDX-License-Identifier: GPL-3.0-or-later
use std::{
    fs, io,
    io::Write,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

const PERIOD: Duration = Duration::from_millis(20);
const LATE: Duration = Duration::from_millis(70);
const WINDOW: Duration = Duration::from_secs(30);
// Keep the original startup sampler and its ABI. Later samples are explicitly
// coarse and cannot rule out a dropout between observations.
const CRUISE: Duration = Duration::from_millis(200);
const BUCKET: Duration = Duration::from_secs(5);
const MIN_XRUN_NOTICE: Duration = Duration::from_secs(10);
const BUCKET_LIMIT: usize = 720;

pub(super) struct Sampler {
    stop: Arc<AtomicBool>,
    worker: Option<JoinHandle<()>>,
}

impl Drop for Sampler {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Some(worker) = self.worker.take() {
            worker.thread().unpark();
            let _ = worker.join();
        }
    }
}

pub(super) fn start(segment: &Path) -> io::Result<Sampler> {
    // 스레드가 CPU를 얻기까지 기다린 시간도 첫 표본 간격에 포함한다.
    let start = Instant::now();
    let segment = segment.to_owned();
    let stop = Arc::new(AtomicBool::new(false));
    let flag = stop.clone();
    let worker = thread::Builder::new()
        .name("DLogdPCM".into())
        .spawn(move || {
            let scheduling = schedule(&crate::path("/dev/cpuctl/apps/tasks"));
            sample(&segment, &crate::path("/proc"), scheduling, start, &flag, false);
        })?;
    Ok(Sampler {
        stop,
        worker: Some(worker),
    })
}

fn schedule(tasks: &Path) -> (&'static str, &'static str) {
    // Linux의 tasks는 스레드 ID를 받는다. setpriority(..., 0, ...)도 호출 스레드에만 적용된다.
    let tid = crate::sys::process::tid();
    let moved = fs::OpenOptions::new()
        .append(true)
        .open(tasks)
        .and_then(|mut f| writeln!(f, "{tid}"))
        .is_ok();
    let raised = crate::sys::process::priority(0, 0);
    (
        if moved { "apps" } else { "unavailable" },
        if raised { "0" } else { "unavailable" },
    )
}

fn entries(dir: &Path) -> impl Iterator<Item = fs::DirEntry> {
    fs::read_dir(dir).into_iter().flatten().flatten()
}

fn status_files(proc: &Path) -> Vec<PathBuf> {
    let mut paths = Vec::new();
    for card in entries(&proc.join("asound"))
        .filter(|e| e.file_name().as_encoded_bytes().starts_with(b"card"))
    {
        for pcm in entries(&card.path()) {
            let name = pcm.file_name();
            let name = name.as_encoded_bytes();
            if !name.starts_with(b"pcm") || !name.ends_with(b"p") {
                continue;
            }
            for sub in entries(&pcm.path())
                .filter(|e| e.file_name().as_encoded_bytes().starts_with(b"sub"))
            {
                let status = sub.path().join("status");
                if status.is_file() {
                    paths.push(status);
                }
            }
        }
    }
    paths
}

fn mixer(proc: &Path) -> Option<PathBuf> {
    let mut other = None;
    let mut count = 0;
    for process in entries(proc) {
        if !process
            .file_name()
            .as_encoded_bytes()
            .iter()
            .all(u8::is_ascii_digit)
        {
            continue;
        }
        let dir = process.path();
        if fs::read_to_string(dir.join("comm"))
            .ok()
            .as_deref()
            .map(str::trim_end)
            != Some("mediaserver")
        {
            continue;
        }
        for task in entries(&dir.join("task")) {
            let dir = task.path();
            let Ok(name) = fs::read_to_string(dir.join("comm")) else {
                continue;
            };
            if name.trim_end() == "AudioOut_65" {
                return Some(dir.join("schedstat"));
            }
            if name.starts_with("AudioOut_") {
                other = Some(dir.join("schedstat"));
                count += 1;
            }
        }
    }
    if count == 1 {
        other
    } else {
        None
    }
}

fn delay_us(mixer: Option<&Path>) -> Option<u64> {
    let value = fs::read_to_string(mixer?).ok()?;
    Some(value.split_ascii_whitespace().nth(1)?.parse::<u64>().ok()? / 1000)
}

// ALSA reports the opener of a playback substream. This may be the shared
// mediaserver, and does not identify the audio client or a physical speaker.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) enum Xrun {
    #[default]
    Unknown,
    Multiple,
    Stream([u8; 3], &'static str),
}

fn index(raw: &str) -> Option<u8> {
    if raw.len() > 3 || !raw.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    raw.parse().ok()
}

fn device(status: &Path) -> Option<[u8; 3]> {
    let mut dirs = status.ancestors().skip(1);
    let sub = dirs.next()?.file_name()?.to_str()?.strip_prefix("sub")?;
    let pcm = dirs.next()?.file_name()?.to_str()?.strip_prefix("pcm")?.strip_suffix('p')?;
    let card = dirs.next()?.file_name()?.to_str()?.strip_prefix("card")?;
    Some([index(card)?, index(pcm)?, index(sub)?])
}

fn owner(proc: &Path, pid: u32) -> Option<&'static str> {
    use std::io::Read;
    let mut cmd = Vec::new();
    fs::File::open(proc.join(pid.to_string()).join("cmdline")).ok()?
        .take(128).read_to_end(&mut cmd).ok()?;
    let name = cmd.split(|&b| b == 0).next()?;
    Some(match name {
        b"" => return None,
        part if part == b"/system/bin/mediaserver" || part == b"mediaserver" => "mediaserver",
        part if part == b"com.google.android.projection.sink" => "aa",
        part if part == b"com.daudio.app.dipo" => "carplay",
        part if part == b"com.android.bluetooth" => "bt",
        _ => "other",
    })
}

impl Xrun {
    fn marker(self) -> String {
        match self {
            Self::Unknown => "xrun v=1 active=1".into(),
            Self::Multiple => "xrun v=2 active=1 device=multiple".into(),
            Self::Stream([card, pcm, sub], owner) => {
                format!("xrun v=2 active=1 card={card} pcm={pcm} sub={sub} owner={owner}")
            }
        }
    }

    pub(crate) fn parse(msg: &[u8]) -> Option<Self> {
        match msg {
            part if part == b"xrun v=1 active=1" => return Some(Self::Unknown),
            part if part == b"xrun v=2 active=1 device=multiple" => return Some(Self::Multiple),
            _ => (),
        }
        let mut words = std::str::from_utf8(msg.strip_prefix(b"xrun v=2 active=1 ")?).ok()?.split(' ');
        let card = index(words.next()?.strip_prefix("card=")?)?;
        let pcm = index(words.next()?.strip_prefix("pcm=")?)?;
        let sub = index(words.next()?.strip_prefix("sub=")?)?;
        let value = words.next()?.strip_prefix("owner=")?;
        let owner = ["mediaserver", "aa", "carplay", "bt", "other", "unknown"]
            .into_iter().find(|&s| value == s)?;
        words.next().is_none().then_some(Self::Stream([card, pcm, sub], owner))
    }

    pub(crate) fn append(self, meta: &mut String) {
        use std::fmt::Write;
        match self {
            Self::Stream([card, pcm, sub], owner) => {
                let _ = writeln!(meta, "pcm_card={card}\npcm_device={pcm}\npcm_sub={sub}\npcm_owner={owner}");
            }
            Self::Multiple => meta.push_str("pcm_device=multiple\npcm_owner=unknown\n"),
            Self::Unknown => meta.push_str("pcm_device=unknown\npcm_owner=unknown\n"),
        }
    }
}

#[derive(Default)]
struct Observation {
    running: bool,
    xrun: bool,
    multiple: bool,
    stream: Option<[u8; 3]>,
    owner_pid: Option<u32>,
    lost: bool,
    avail: Option<u64>,
}

impl Observation {
    fn status(&mut self, path: &Path, status: &str) {
        let mut state = "";
        for line in status.lines() {
            let mut words = line.split_ascii_whitespace();
            match words.next() {
                Some("closed") => {
                    state = "closed";
                    break;
                }
                Some("state:") => state = words.next().unwrap_or(""),
                Some("avail:") => {
                    if let Some(v) = words
                        .next()
                        .filter(|s| s.len() < 10 && s.bytes().all(|b| b.is_ascii_digit()))
                    {
                        self.avail = self.avail.max(v.parse().ok());
                    }
                }
                _ => (),
            }
        }
        match state {
            "XRUN" => {
                self.multiple = self.xrun;
                self.xrun = true;
                self.stream = device(path);
                self.owner_pid = status.lines().find_map(|line| {
                    let (key, value) = line.split_once(':')?;
                    let value = value.trim_ascii();
                    if key.trim_ascii() != "owner_pid" || !value.bytes().all(|c| c.is_ascii_digit()) {
                        return None;
                    }
                    value.parse::<u32>().ok().filter(|&pid| (1..=4_194_304).contains(&pid))
                });
            }
            "RUNNING" => self.running = true,
            "closed" | "OPEN" | "SETUP" | "PREPARED" | "PAUSED" | "DRAINING" | "SUSPENDED"
            | "DISCONNECTED" => (),
            _ => self.lost = true,
        }
    }

    fn source(&self, proc: &Path) -> Xrun {
        if self.multiple {
            return Xrun::Multiple;
        }
        match self.stream {
            Some(id) => Xrun::Stream(id, self.owner_pid.and_then(|pid| owner(proc, pid)).unwrap_or("unknown")),
            None => Xrun::Unknown,
        }
    }
}

#[derive(Default)]
struct Stats {
    ticks: u32,
    active: u32,
    late: u32,
    xruns: u32,
    first_xrun: Option<Xrun>,
    unknown: u32,
    delay_unknown: u32,
    sum_us: u64,
    valid_ms: u64,
    interval_ms: u64,
    max_interval_ms: u64,
    avail: Option<u64>,
    max_avail: Option<u64>,
}

impl Stats {
    // Resolve at the first XRUN in a bucket and on a notified edge only.
    // Never search /proc on every tick of a persistent underrun.
    fn capture(&mut self, obs: &Observation, notice: &mut XrunNotice, now: Instant, proc: &Path) {
        let edge = notice.edge(obs.xrun, now);
        if obs.xrun && (edge || self.first_xrun.is_none()) {
            let source = obs.source(proc);
            self.first_xrun.get_or_insert(source);
            if edge {
                crate::climate::alog("DanpungPCM", &source.marker());
            }
        }
    }

    fn source_fields(&self) -> String {
        match self.first_xrun {
            Some(Xrun::Stream([card, pcm, sub], owner)) => {
                format!(" first_xrun_card={card} first_xrun_pcm={pcm} first_xrun_sub={sub} first_xrun_owner={owner}")
            }
            Some(Xrun::Multiple) => " first_xrun_pcm=multiple".into(),
            Some(Xrun::Unknown) => " first_xrun_pcm=unknown".into(),
            None => String::new(),
        }
    }

    fn tick(&mut self, gap: Duration, observed: Observation, delay: Option<u64>) {
        self.observe(gap, observed, delay, LATE);
    }

    fn observe(&mut self, gap: Duration, observed: Observation, delay: Option<u64>, late: Duration) {
        self.interval_ms = gap.as_millis() as u64;
        self.max_interval_ms = self.max_interval_ms.max(self.interval_ms);
        self.ticks += 1;
        self.active += u32::from(observed.running || observed.xrun);
        self.xruns += u32::from(observed.xrun);
        self.late += u32::from(gap >= late);
        self.unknown +=
            u32::from(gap >= late || observed.lost || !(observed.running || observed.xrun));
        if let Some(us) = delay.filter(|_| gap < late) {
            self.sum_us = self.sum_us.saturating_add(us);
            self.valid_ms += self.interval_ms;
        } else {
            self.delay_unknown += 1;
        }
        self.avail = observed.avail;
        self.max_avail = self.max_avail.max(self.avail);
    }

    fn xrun(&self) -> &'static str {
        if self.xruns > 0 {
            "1"
        } else if self.late > 0 {
            "indeterminate"
        } else {
            "0"
        }
    }

    fn report(&self, output: &Path, (group, nice): (&str, &str)) -> io::Result<()> {
        let number = |v: Option<u64>, missing: &str| {
            v.map(|v| v.to_string()).unwrap_or_else(|| missing.into())
        };
        let xrun = self.xrun();
        let delay = (self.delay_unknown == 0 && self.ticks > 0).then_some(self.sum_us / 1000);
        let result = format!(
            "period_ms=20 interval_ms={} max_interval_ms={} samples={} active_samples={} late_samples={} \
             xrun={xrun} xrun_samples={} xrun_indeterminate={} avail={} max_avail={} \
             run_delay_ms={} run_delay_valid_us={} run_delay_valid_ms_window={} run_delay_indeterminate={} \
             sched_group={group} sched_nice={nice}{}\n",
            self.interval_ms, self.max_interval_ms, self.ticks, self.active, self.late,
            self.xruns, self.unknown, number(self.avail, "unknown"), number(self.max_avail, "unknown"),
            number(delay, "indeterminate"), self.sum_us, self.valid_ms, self.delay_unknown, self.source_fields());
        super::atomic(output, result.as_bytes())
    }
}

fn sample(
    segment: &Path,
    proc: &Path,
    scheduling: (&str, &str),
    start: Instant,
    stop: &AtomicBool,
    startup_only: bool,
) {
    let output = segment.join("pcm.stats");
    let mut stats = Stats::default();
    let mut paths = status_files(proc);
    let mut source = mixer(proc);
    let mut old = delay_us(source.as_deref());
    let mut previous = start;
    let mut report = start;
    let mut scan = start;
    let mut notice = XrunNotice::default();
    let mut deadline = start + PERIOD;
    while !stop.load(Ordering::Acquire) && previous.duration_since(start) < WINDOW {
        if let Some(wait) = deadline.checked_duration_since(Instant::now()) {
            thread::park_timeout(wait);
            continue;
        }
        let mut obs = Observation::default();
        for path in &paths {
            match fs::read_to_string(path) {
                Ok(s) => obs.status(path, &s),
                Err(_) => obs.lost = true,
            }
        }
        let current = delay_us(source.as_deref());
        let now = Instant::now();
        let delta = current.and_then(|n| n.checked_sub(old?));
        stats.capture(&obs, &mut notice, now, proc);
        stats.tick(now.duration_since(previous), obs, delta);
        previous = now;
        old = current;
        // 한 주기 이상 지연되면 누락한 틱을 가상 표본으로 메우지 않는다.
        deadline += PERIOD;
        if deadline <= now {
            deadline = now + PERIOD;
        }
        if now.duration_since(report) >= Duration::from_secs(1) {
            let _ = stats.report(&output, scheduling);
            paths = status_files(proc);
            report = now;
        }
        if current.is_none() && now.duration_since(scan) >= Duration::from_secs(5) {
            source = mixer(proc);
            scan = now;
        }
    }
    let _ = stats.report(&output, scheduling);
    if !startup_only && !stop.load(Ordering::Acquire) {
        monitor(segment, proc, start, stop, notice);
    }
}

#[derive(Default)]
struct XrunNotice {
    previous: bool,
    last: Option<Instant>,
}

impl XrunNotice {
    fn edge(&mut self, active: bool, now: Instant) -> bool {
        let rising = active && !self.previous;
        self.previous = active;
        if rising && self.last.is_none_or(|t| now.saturating_duration_since(t) >= MIN_XRUN_NOTICE) {
            self.last = Some(now);
            return true;
        }
        false
    }
}

fn row(start: Instant, now: Instant, s: &Stats) -> String {
    let wall = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_millis());
    format!("v=1 wall_ms={wall} elapsed_ms={} period_ms={} samples={} active={} late={} unknown={} xrun_samples={} max_gap_ms={} max_avail={} run_delay_us={} run_delay_unknown={}{}",
        now.saturating_duration_since(start).as_millis(), CRUISE.as_millis(),
        s.ticks, s.active, s.late, s.unknown, s.xruns, s.max_interval_ms,
        s.max_avail.map_or(-1, |n| n as i64), s.sum_us, s.delay_unknown, s.source_fields())
}

fn monitor(segment: &Path, proc: &Path, start: Instant, stop: &AtomicBool, mut notice: XrunNotice) {
    let mut previous = Instant::now();
    let mut window = previous;
    let mut paths = status_files(proc);
    let mut source = mixer(proc);
    let mut old = delay_us(source.as_deref());
    let mut count = 0;
    let mut stats = Stats::default();
    let mut buf = String::with_capacity(256);
    while !stop.load(Ordering::Acquire) {
        if let Some(wait) = (previous + CRUISE).checked_duration_since(Instant::now()) {
            thread::park_timeout(wait);
            continue;
        }
        let mut obs = Observation::default();
        for path in &paths {
            buf.clear();
            let result = fs::File::open(path).and_then(|f| {
                use std::io::Read;
                f.take(4096).read_to_string(&mut buf)
            });
            if result.is_ok() { obs.status(path, &buf); } else { obs.lost = true; }
        }
        let delay = delay_us(source.as_deref());
        let now = Instant::now();
        stats.capture(&obs, &mut notice, now, proc);
        let gap = now.duration_since(previous);
        stats.observe(gap, obs, delay.and_then(|d| d.checked_sub(old?)), CRUISE + LATE);
        old = delay;
        previous = now;
        if now.duration_since(window) >= BUCKET {
            let _ = super::sample::append(segment, "pcm-long.stats", &row(start, now, &stats), &mut count, BUCKET_LIMIT);
            window = now;
            stats = Stats::default();
            paths = status_files(proc);
            if delay.is_none() {
                source = mixer(proc);
                old = delay_us(source.as_deref());
            }
        }
    }
    if stats.ticks > 0 {
        let _ = super::sample::append(segment, "pcm-long.stats", &row(start, previous, &stats), &mut count, BUCKET_LIMIT);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_underrunning_substream_contributes_a_typed_owner() {
        let root = std::env::temp_dir().join(format!("danpung-pcm-owner-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        fs::create_dir(root.join("27")).unwrap();
        let cmd = root.join("27/cmdline");
        fs::write(&cmd, b"/system/bin/mediaserver\0private").unwrap();
        let xrun = Path::new("asound/card0/pcm12p/sub1/status");
        let other = Path::new("asound/card1/pcm1p/sub0/status");
        let mut obs = Observation::default();
        obs.status(other, "state: RUNNING\nowner_pid: 99\n");
        obs.status(xrun, "state: XRUN\nowner_pid   : 27\navail: 57\n");
        obs.status(other, "state: PREPARED\nowner_pid: 99\n");
        let expected = Xrun::Stream([0, 12, 1], "mediaserver");
        assert_eq!(obs.source(&root), expected);
        let now = Instant::now();
        let mut notice = XrunNotice { previous: true, last: Some(now) };
        let mut stats = Stats::default();
        stats.capture(&obs, &mut notice, now, &root);
        let exported = row(now, now, &stats);
        assert!(exported.contains("first_xrun_card=0 first_xrun_pcm=12 first_xrun_sub=1 first_xrun_owner=mediaserver"));
        assert!(!exported.contains("private"));
        fs::write(&cmd, b"com.google.android.projection.sink.other\0").unwrap();
        assert_eq!(obs.source(&root), Xrun::Stream([0, 12, 1], "other"));
        fs::remove_dir_all(root.join("27")).unwrap();
        assert_eq!(obs.source(&root), Xrun::Stream([0, 12, 1], "unknown"));
        obs.status(other, "state: XRUN\nowner_pid: 14\n");
        assert_eq!(obs.source(&root), Xrun::Multiple);
        fs::remove_dir(root).unwrap();
        for x in [expected, Xrun::Multiple, Xrun::Unknown] {
            assert_eq!(Xrun::parse(x.marker().as_bytes()), Some(x));
        }
        for msg in [
            "xrun v=2 active=1 card=999 pcm=2 sub=1 owner=unknown",
            "xrun v=2 active=1 card=0 pcm=-2 sub=1 owner=aa",
            "xrun v=2 active=1 card=0 pcm=2 sub=1 owner=private",
            "xrun v=2 active=1 card=0 pcm=2 sub=1 owner=aa extra",
            "xrun v=2 active=1 device=multiple\nextra",
        ] {
            assert_eq!(Xrun::parse(msg.as_bytes()), None);
        }
    }

    #[test]
    fn long_pcm_observation_keeps_cadence_and_limits_notices() {
        let now = Instant::now();
        let mut n = XrunNotice::default();
        assert!(n.edge(true, now));
        assert!(!n.edge(true, now + MIN_XRUN_NOTICE));
        assert!(!n.edge(false, now + MIN_XRUN_NOTICE));
        assert!(n.edge(true, now + MIN_XRUN_NOTICE));
        assert!(!n.edge(false, now + MIN_XRUN_NOTICE));
        assert!(!n.edge(true, now + MIN_XRUN_NOTICE + CRUISE));
        let mut s = Stats::default();
        s.observe(CRUISE, Observation { running: true, ..Default::default() }, Some(300), CRUISE + LATE);
        s.observe(CRUISE + LATE, Observation { xrun: true, ..Default::default() }, Some(100), CRUISE + LATE);
        assert_eq!((s.ticks, s.xruns, s.late, s.sum_us), (2, 1, 1, 300));
        let line = row(now, now + WINDOW + BUCKET, &s);
        assert!(line.contains("elapsed_ms=35000 period_ms=200 samples=2"));
        assert!(line.contains("xrun_samples=1"));
    }

    #[test]
    fn seventy_ms_gap_invalidates_both_measurements_even_while_running() {
        let running = || {
            let mut o = Observation::default();
            o.status(Path::new("status"), "state: RUNNING\navail: 32\n");
            o
        };
        let mut stats = Stats::default();
        stats.tick(LATE - Duration::from_nanos(1), running(), Some(123));
        assert_eq!(
            (stats.unknown, stats.delay_unknown, stats.late, stats.sum_us),
            (0, 0, 0, 123)
        );
        stats.tick(LATE, running(), Some(700));
        assert_eq!(
            (stats.unknown, stats.delay_unknown, stats.late, stats.sum_us),
            (1, 1, 1, 123)
        );
        assert_eq!(stats.valid_ms, 69);
        assert_eq!(stats.xrun(), "indeterminate");
        let mut observed_xrun = Observation::default();
        observed_xrun.status(Path::new("status"), "state: XRUN\n");
        stats.tick(PERIOD, observed_xrun, Some(10));
        assert_eq!(stats.xruns, 1);
        assert_eq!(stats.xrun(), "1");
    }

    #[test]
    fn closed_missing_and_observed_xrun_are_distinct() {
        let mut stats = Stats::default();
        let mut obs = Observation::default();
        obs.status(Path::new("status"), "closed\n");
        obs.status(Path::new("status"), "state: XRUN\navail: 57\n");
        stats.tick(PERIOD, obs, None);
        let mut obs = Observation::default();
        obs.status(Path::new("status"), "state: RUNNING\navail: 31\n");
        obs.status(Path::new("status"), "unrecognizable");
        stats.tick(PERIOD, obs, Some(1000));
        assert_eq!(
            (
                stats.ticks,
                stats.active,
                stats.xruns,
                stats.unknown,
                stats.delay_unknown
            ),
            (2, 2, 1, 1, 1)
        );
        assert_eq!((stats.avail, stats.max_avail), (Some(31), Some(57)));
        assert_eq!(stats.xrun(), "1");
    }

    #[test]
    fn worker_registers_own_tid_and_publishes_indeterminate_startup_gap() {
        let root = std::env::temp_dir().join(format!("danpung-pcm-worker-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let proc = root.join("proc");
        let playback = proc.join("asound/card0/pcm0p/sub0");
        let task = proc.join("15/task/17");
        fs::create_dir_all(&playback).unwrap();
        fs::create_dir_all(&task).unwrap();
        fs::write(playback.join("status"), "state: RUNNING\navail: 32\n").unwrap();
        fs::write(proc.join("15/comm"), "mediaserver\n").unwrap();
        fs::write(task.join("comm"), "AudioOut_65\n").unwrap();
        fs::write(task.join("schedstat"), "2000000 5000000 1\n").unwrap();
        fs::write(root.join("tasks"), "").unwrap();
        assert_eq!(delay_us(mixer(&proc).as_deref()), Some(5000));
        thread::scope(|scope| {
            scope.spawn(|| {
                let sched = schedule(&root.join("tasks"));
                let tid = fs::read_to_string(root.join("tasks")).unwrap();
                assert_ne!(tid.trim(), std::process::id().to_string());
                assert!(Path::new("/proc/self/task").join(tid.trim()).is_dir());
                sample(
                    &root,
                    &proc,
                    sched,
                    Instant::now() - WINDOW,
                    &AtomicBool::new(false),
                    true,
                );
            });
        });
        let result = fs::read_to_string(root.join("pcm.stats")).unwrap();
        fs::remove_dir_all(root).unwrap();
        for field in [
            "xrun=indeterminate",
            "xrun_indeterminate=1",
            "avail=32",
            "run_delay_ms=indeterminate",
            "active_samples=1",
            "sched_group=apps",
        ] {
            assert!(
                result.split_ascii_whitespace().any(|w| w == field),
                "{result}"
            );
        }
    }
}
