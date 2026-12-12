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
            sample(&segment, &crate::path("/proc"), scheduling, start, &flag);
        })?;
    Ok(Sampler {
        stop,
        worker: Some(worker),
    })
}

fn schedule(tasks: &Path) -> (&'static str, &'static str) {
    extern "C" {
        fn gettid() -> i32;
        fn setpriority(which: i32, who: u32, nice: i32) -> i32;
    }
    // Linux의 tasks는 스레드 ID를 받는다. setpriority(..., 0, ...)도 호출 스레드에만 적용된다.
    let tid = unsafe { gettid() };
    let moved = fs::OpenOptions::new()
        .append(true)
        .open(tasks)
        .and_then(|mut f| writeln!(f, "{tid}"))
        .is_ok();
    let raised = unsafe { setpriority(0, 0, 0) } == 0;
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

#[derive(Default)]
struct Observation {
    running: bool,
    xrun: bool,
    lost: bool,
    avail: Option<u64>,
}

impl Observation {
    fn status(&mut self, status: &str) {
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
            "XRUN" => self.xrun = true,
            "RUNNING" => self.running = true,
            "closed" | "OPEN" | "SETUP" | "PREPARED" | "PAUSED" | "DRAINING" | "SUSPENDED"
            | "DISCONNECTED" => (),
            _ => self.lost = true,
        }
    }
}

#[derive(Default)]
struct Stats {
    ticks: u32,
    active: u32,
    late: u32,
    xruns: u32,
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
    fn tick(&mut self, gap: Duration, observed: Observation, delay: Option<u64>) {
        self.interval_ms = gap.as_millis() as u64;
        self.max_interval_ms = self.max_interval_ms.max(self.interval_ms);
        self.ticks += 1;
        self.active += u32::from(observed.running || observed.xrun);
        self.xruns += u32::from(observed.xrun);
        self.late += u32::from(gap >= LATE);
        self.unknown +=
            u32::from(gap >= LATE || observed.lost || !(observed.running || observed.xrun));
        if let Some(us) = delay.filter(|_| gap < LATE) {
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
             sched_group={group} sched_nice={nice}\n",
            self.interval_ms, self.max_interval_ms, self.ticks, self.active, self.late,
            self.xruns, self.unknown, number(self.avail, "unknown"), number(self.max_avail, "unknown"),
            number(delay, "indeterminate"), self.sum_us, self.valid_ms, self.delay_unknown);
        super::atomic(output, result.as_bytes())
    }
}

fn sample(
    segment: &Path,
    proc: &Path,
    scheduling: (&str, &str),
    start: Instant,
    stop: &AtomicBool,
) {
    let output = segment.join("pcm.stats");
    let mut stats = Stats::default();
    let mut paths = status_files(proc);
    let mut source = mixer(proc);
    let mut old = delay_us(source.as_deref());
    let mut previous = start;
    let mut report = start;
    let mut scan = start;
    let mut deadline = start + PERIOD;
    while !stop.load(Ordering::Acquire) && previous.duration_since(start) < WINDOW {
        if let Some(wait) = deadline.checked_duration_since(Instant::now()) {
            thread::park_timeout(wait);
            continue;
        }
        let mut obs = Observation::default();
        for path in &paths {
            match fs::read_to_string(path) {
                Ok(s) => obs.status(&s),
                Err(_) => obs.lost = true,
            }
        }
        let current = delay_us(source.as_deref());
        let now = Instant::now();
        let delta = current.and_then(|n| n.checked_sub(old?));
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
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seventy_ms_gap_invalidates_both_measurements_even_while_running() {
        let running = || {
            let mut o = Observation::default();
            o.status("state: RUNNING\navail: 32\n");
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
        observed_xrun.status("state: XRUN\n");
        stats.tick(PERIOD, observed_xrun, Some(10));
        assert_eq!(stats.xruns, 1);
        assert_eq!(stats.xrun(), "1");
    }

    #[test]
    fn closed_missing_and_observed_xrun_are_distinct() {
        let mut stats = Stats::default();
        let mut obs = Observation::default();
        obs.status("closed\n");
        obs.status("state: XRUN\navail: 57\n");
        stats.tick(PERIOD, obs, None);
        let mut obs = Observation::default();
        obs.status("state: RUNNING\navail: 31\n");
        obs.status("unrecognizable");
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
