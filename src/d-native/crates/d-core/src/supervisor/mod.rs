// SPDX-License-Identifier: GPL-3.0-or-later
mod auxiliary;
mod barrier;
mod storage;
pub(crate) use sample::scenario_snap;
pub(crate) use storage::free_mib;
mod conn;
mod pcm;
mod sample;
mod stream;
mod tbt;
#[cfg(test)]
mod tests;

use crate::logd::{BasicFilter, DetailFilter, FeedStatus, Filter, Start};
use crate::{
    path, prop,
    sys::{atomic, logger, tz::Zone},
};
use std::{
    fs::{self, File, OpenOptions},
    io,
    os::{
        fd::AsRawFd,
        unix::fs::{OpenOptionsExt, PermissionsExt},
    },
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc::RecvTimeoutError,
    },
    thread,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use stream::{Pump, Source};

static STOP: AtomicBool = AtomicBool::new(false);
static WAKE: AtomicBool = AtomicBool::new(false);
const TICK: Duration = Duration::from_millis(50);
const DRAIN: Duration = Duration::from_secs(15);

extern "C" {
    fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
    fn flock(fd: i32, operation: i32) -> i32;
    fn umask(mode: u32) -> u32;
}
extern "C" fn notify(sig: i32) {
    if sig == 10 {
        WAKE.store(true, Ordering::Relaxed);
    } else if sig != 1 {
        STOP.store(true, Ordering::Relaxed);
    }
}
pub(crate) fn install_signals() -> bool {
    [1, 2, 10, 15]
        .iter()
        .all(|&sig| unsafe { signal(sig, notify) != usize::MAX })
}
fn read(file: &Path) -> String {
    if regular(file) {
        fs::read_to_string(file).unwrap_or_default()
    } else {
        String::new()
    }
}
fn regular(file: &Path) -> bool {
    fs::symlink_metadata(file).is_ok_and(|m| m.is_file())
}
fn property(key: &str) -> String {
    prop::get(key).unwrap_or_default().trim_end().into()
}

// Only the OEM cache publishes 1 (ACC 255/7) or 0 (ACC 0). A failed read
// cannot release a known stop, including after a USB-triggered service restart.
pub(crate) fn power_stopped() -> bool {
    match property("sys.danpung.accstop").as_str() {
        "1" => true,
        "0" => false,
        _ => {
            let boot = read(&path("/data/nemesis/danpung-log/run/power.paused"));
            !boot.is_empty() && boot == crate::ctl::boot()
        }
    }
}

struct Runtime {
    root: PathBuf,
    run: PathBuf,
    control: PathBuf,
    boot: String,
    zone: Zone,
}
impl Runtime {
    fn new() -> io::Result<Self> {
        unsafe extern "C" { fn geteuid() -> u32; }
        if std::env::var_os("DANPUNG_ROOT").is_none() && unsafe { geteuid() } != 0 {
            return Err(io::ErrorKind::PermissionDenied.into());
        }
        let root = path("/data/nemesis/danpung-log");
        crate::ctl::dirs()?;
        let control = path("/data/nemesis/danpung-control");
        if control.ancestors().any(Path::is_symlink) {
            return Err(io::ErrorKind::PermissionDenied.into());
        }
        fs::create_dir_all(&control)?;
        fs::set_permissions(&control, fs::Permissions::from_mode(0o755))?;
        let boot = crate::ctl::boot();
        if boot.is_empty() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        Ok(Self {
            run: root.join("run"),
            root,
            control,
            boot,
            zone: Zone::system(),
        })
    }
    fn collecting(&self) -> bool {
        self.run.join("lock/collecting").exists()
            && crate::ctl::live(read(&self.run.join("lock/owner")).trim_end()).is_some()
    }
    fn now(&self) -> String {
        let time = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default();
        let (day, clock) = self.zone.stamp(time.as_secs() as i32, time.subsec_nanos());
        format!("{day} {clock}")
    }
    fn stopping(&self) -> bool {
        STOP.load(Ordering::Relaxed) || self.run.join("stop.request").symlink_metadata().is_ok()
    }
    fn disabled(&self) -> bool {
        ["D.off", "D.off.safemode", "DCore.off", "DLogd.off"]
            .iter()
            .any(|f| self.control.join(f).symlink_metadata().is_ok())
    }
    fn wanted(&self) -> bool {
        regular(&self.root.join("session"))
            || (property("persist.danpung.lane.log") == "1"
                && read(&self.run.join("paused")).trim_end() != self.boot)
    }
    // Manual recordings include the bounded AA slots in both modes.
    // Keep ordinary background logging and fault capture free of raw traffic.
    fn raw_requested(&self) -> bool {
        regular(&self.root.join("session")) || crate::ctl::dev_on()
    }
    fn requested_day(&self) -> Option<String> {
        ["reattach.request", "reattach.detail"]
            .iter()
            .find_map(|file| {
                let row = read(&self.run.join(file));
                let (boot, day) = row.trim_end().split_once(' ')?;
                (boot == self.boot && valid_day(day)).then(|| day.to_owned())
            })
    }
    fn state(&self, value: &str) -> io::Result<()> {
        atomic(&self.run.join("state"), format!("{value}\n").as_bytes())
    }
}

fn valid_day(value: &str) -> bool {
    let Some((month, day)) = value.split_once('-') else {
        return false;
    };
    let last = match month {
        "02" => "29",
        "04" | "06" | "09" | "11" => "30",
        "01" | "03" | "05" | "07" | "08" | "10" | "12" => "31",
        _ => return false,
    };
    matches!(day.as_bytes(), [b'0'..=b'9', b'0'..=b'9']) && day > "00" && day <= last
}

struct Owner<'a> {
    rt: &'a Runtime,
    id: String,
    _lock: File,
}
impl<'a> Owner<'a> {
    fn acquire(rt: &'a Runtime) -> io::Result<Option<Self>> {
        let lock = File::open(&rt.run)?;
        if unsafe { flock(lock.as_raw_fd(), 2 | 4) } != 0 {
            let e = io::Error::last_os_error();
            return if e.kind() == io::ErrorKind::WouldBlock {
                Ok(None)
            } else {
                Err(e)
            };
        }
        if crate::ctl::owned("logd").is_some() {
            return Ok(None);
        }
        // 이미 남아 있던 요청만 등록 전에 회수한다. 등록 뒤 새 요청은 지우지 않는다.
        let request = rt.run.join("stop.request");
        if request.symlink_metadata().is_ok() {
            fs::remove_file(request)?;
        }
        let identity = crate::ctl::identity(std::process::id()).ok_or(io::ErrorKind::NotFound)?;
        let id = format!("{identity}\n");
        rt.state("starting")?;
        atomic(&rt.run.join("logd.pid"), id.as_bytes())?;
        Ok(Some(Self {
            rt,
            id,
            _lock: lock,
        }))
    }
    fn restore(&self) -> io::Result<bool> {
        let file = self.rt.run.join("logd.pid");
        if read(&file) == self.id {
            return Ok(true);
        }
        if crate::ctl::owned("logd").is_some() {
            return Ok(false);
        }
        atomic(&file, self.id.as_bytes())?;
        Ok(true)
    }
    fn publish(&self, name: &str) -> io::Result<()> {
        atomic(&self.rt.run.join(name), self.id.as_bytes())
    }
    fn unpublish(&self, name: &str) -> io::Result<()> {
        let file = self.rt.run.join(name);
        if read(&file) == self.id {
            fs::remove_file(file)?;
        }
        Ok(())
    }
}
impl Drop for Owner<'_> {
    fn drop(&mut self) {
        for name in ["ddetailf.pid", "dfilter.pid", "logd.pid"] {
            let _ = self.unpublish(name);
        }
    }
}

#[derive(Debug, Eq, PartialEq)]
enum End {
    Stopped,
    Parked,
    Idle,
    LowSpace,
    Delegate,
    Unsupported,
    Superseded,
}
impl End {
    fn state(&self) -> &'static str {
        match self {
            Self::Idle => "idle",
            Self::Parked => "parked",
            Self::LowSpace => "low_space",
            Self::Unsupported => "unsupported",
            _ => "stopped",
        }
    }
}

fn until_ready(rt: &Runtime, owner: &Owner<'_>) -> io::Result<Option<End>> {
    while rt.collecting() && !rt.run.join("lock/resume").exists() {
        if rt.stopping() {
            return Ok(Some(End::Stopped));
        }
        thread::sleep(TICK);
    }
    if !owner.restore()? {
        return Ok(Some(End::Superseded));
    }
    while property("sys.boot_completed") != "1" {
        for _ in 0..20 {
            if rt.stopping() {
                return Ok(Some(End::Stopped));
            }
            if rt.disabled() {
                return Ok(Some(End::Delegate));
            }
            thread::sleep(TICK);
        }
    }
    if rt.stopping() {
        return Ok(Some(End::Stopped));
    }
    if crate::ctl::tier() == "unsupported" {
        return Ok(Some(End::Unsupported));
    }
    if regular(&rt.control.join("settings.txn")) && crate::ctl::run(&["ui-state".into()]) != 0 {
        return Err(io::Error::other("settings recovery"));
    }
    if !rt.wanted() {
        if property("persist.danpung.lane.log") != "1" && property("persist.danpung.log") != "0" {
            prop::set("persist.danpung.log", "0")?;
        }
        return Ok(Some(End::Idle));
    }
    if rt.disabled() {
        return Ok(Some(End::Delegate));
    }
    if power_stopped() {
        return Ok(Some(End::Parked));
    }
    storage::resume_latest(rt)?;
    Ok(None)
}

// 링 이름까지 토큰에 넣어 다른 링에 복제된 마커의 승인을 막는다.
struct Boundary {
    main: String,
    system: String,
}
impl Boundary {
    fn new(name: &str) -> Self {
        Self {
            main: format!("{name}:main"),
            system: format!("{name}:system"),
        }
    }
    fn start(&self, floor: &str) -> Start {
        Start {
            skip: floor.as_bytes().to_vec(),
            epoch: self.main.as_bytes().to_vec(),
            epoch2: self.system.as_bytes().to_vec(),
            markers: 2,
        }
    }
    fn write(&self) -> io::Result<()> {
        logger::log_epoch(&self.main, &self.system)
    }
}

fn filter_error(rc: i32) -> io::Error {
    io::Error::other(format!("logd filter rc={rc}"))
}
fn finish<F: Filter>(filter: Option<F>) -> io::Result<()> {
    match filter.map(|f| f.finish(None)) {
        None | Some(0) => Ok(()),
        Some(rc) => Err(filter_error(rc)),
    }
}

struct Active<'a> {
    rt: &'a Runtime,
    owner: &'a Owner<'a>,
    seg: auxiliary::Segment,
    boundary: Boundary,
    basic: Option<BasicFilter>,
    detail: Option<DetailFilter>,
    detail_boundary: Option<Boundary>,
    detail_skip: String,
    resume: bool,
    conn: Option<sample::Worker>,
    sampler: Option<sample::Worker>,
    pcm: Option<pcm::Sampler>,
    pump: Pump,
    tbt: Option<tbt::Shadow>,
}

impl Active<'_> {
    fn start_basic(&mut self, skip: &str, seen: [bool; 2]) -> io::Result<()> {
        let start = self.boundary.start(&self.seg.floor);
        let mut basic = BasicFilter::open(&self.seg.dir, &start).map_err(filter_error)?;
        basic.set_dual_epoch(&start.epoch, &start.epoch2);
        basic.resume_ring_input(skip.as_bytes(), seen);
        self.basic = Some(basic);
        Ok(())
    }
    fn start_detail(&mut self, floor: &str, seen: [bool; 2]) -> io::Result<()> {
        let boundary = self.detail_boundary.as_ref().expect("detail boundary");
        let start = boundary.start(floor);
        let mut detail = DetailFilter::open(&self.seg.dir, &start).map_err(filter_error)?;
        detail.resume_ring_input(self.detail_skip.as_bytes(), seen);
        atomic(
            &self.rt.run.join("detail.active"),
            format!("{} {} {floor}\n", self.rt.boot, self.seg.name).as_bytes(),
        )?;
        self.detail = Some(detail);
        self.owner.publish("ddetailf.pid")
    }
    fn finish_detail(&mut self) -> io::Result<()> {
        let result = finish(self.detail.take());
        result.and(self.owner.unpublish("ddetailf.pid"))
    }
    fn detail_sync(&mut self) -> io::Result<()> {
        if self.detail.is_some() {
            let flag = self.rt.control.join("aaraw.on");
            if !self.rt.stopping() && (self.rt.raw_requested() != regular(&flag) || flag.is_symlink()) {
                detail_mode(self.rt, true)?;
            }
            return Ok(());
        }
        if self.rt.stopping() {
            return Ok(());
        }
        detail_mode(self.rt, true)?;
        let floor = if self.detail_skip.is_empty() {
            self.seg.floor.clone()
        } else {
            self.detail_skip.clone()
        };
        self.start_detail(&floor, [false; 2])?;
        self.conn = Some(sample::start(&self.seg.dir, sample::Role::Connection)?);
        Ok(())
    }
    fn stop_workers(&mut self) {
        self.conn.take();
        self.sampler.take();
        self.pcm.take();
        self.tbt.take();
    }
    fn finish_segment(&mut self) -> io::Result<()> {
        self.stop_workers();
        let basic = finish(self.basic.take());
        let detail = self.finish_detail();
        let close = self.seg.close(self.rt);
        basic.and(detail).and(close)?;
        crate::logd::cache_finished_detail(&self.seg.dir);
        Ok(())
    }
    fn rotate(&mut self, day: &str) -> io::Result<()> {
        self.rotate_at(format!("{day} 00:00:00.000|0"), false)
    }
    fn rotate_at(&mut self, floor: String, sealed: bool) -> io::Result<()> {
        let basic_seen = self.basic.as_ref().unwrap().admitted();
        let detail_seen = self.detail.as_ref().map(DetailFilter::admitted);
        self.finish_segment()?;
        if sealed {
            storage::seal_faults(self.rt, &self.seg.name)?;
        }
        self.seg = auxiliary::Segment::create(self.rt)?;
        self.seg.floor = floor.clone();
        self.pcm = Some(pcm::start(&self.seg.dir)?);
        self.seg.metadata(self.rt, false)?;
        let skip = if self.resume && !sealed { floor.as_str() } else { "" };
        self.start_basic(skip, basic_seen)?;
        if !self.rt.stopping() {
            self.sampler = Some(sample::start(&self.seg.dir, sample::Role::Audio)?);
        }
        if let Some(seen) = detail_seen {
            if sealed {
                self.detail_skip.clear();
            } else if !self.detail_skip.is_empty() {
                self.detail_skip = floor.clone();
            }
            self.start_detail(&floor, seen)?;
            if !self.rt.stopping() {
                self.conn = Some(sample::start(&self.seg.dir, sample::Role::Connection)?);
            }
        }
        if !self.rt.stopping() {
            self.seg.beat(self.rt)?;
        }
        Ok(())
    }
    fn forward(&mut self, frame: &stream::Frame) -> io::Result<()> {
        let system = frame.ring == logger::RingId::System;
        for line in frame.line.split_inclusive(|&b| b == b'\n') {
            let line = line.strip_suffix(b"\n").unwrap_or(line);
            if frame.basic {
                let status = self
                    .basic
                    .as_mut()
                    .unwrap()
                    .feed_ring_line(system, line)
                    .map_err(filter_error)?;
                if let FeedStatus::Reattach(day) = status {
                    self.rotate(&day)?;
                    self.basic
                        .as_mut()
                        .unwrap()
                        .feed_ring_line(system, line)
                        .map_err(filter_error)?;
                }
            }
            if frame.basic {
                if let (Some(worker), Some(line)) =
                    (&mut self.tbt, self.basic.as_ref().and_then(BasicFilter::current_tbt))
                {
                    worker.offer(line);
                }
            }
            if frame.detail {
                if let Some(detail) = &mut self.detail {
                    if let FeedStatus::Reattach(day) =
                        detail.feed_ring_line(system, line).map_err(filter_error)?
                    {
                        self.rotate(&day)?;
                        self.detail
                            .as_mut()
                            .unwrap()
                            .feed_ring_line(system, line)
                            .map_err(filter_error)?;
                    }
                }
            }
        }
        Ok(())
    }
    fn collect(&mut self) -> io::Result<End> {
        if self.rt.stopping() {
            return Ok(End::Stopped);
        }
        // 수집 소스와 기본 필터가 준비된 뒤 한 번만 발행한다. 날짜 회전은 이 소유권을 유지한다.
        self.owner.publish("dfilter.pid")?;
        self.sampler = Some(sample::start(&self.seg.dir, sample::Role::Audio)?);
        let mut housekeeping = Instant::now();
        let mut heartbeat = housekeeping;
        let mut stop_check = housekeeping;
        loop {
            // Signals are checked for every frame. Check the on-disk fallback
            // on wake and at the existing idle tick, independent of traffic.
            if STOP.load(Ordering::Relaxed) {
                return Ok(End::Stopped);
            }
            let now = Instant::now();
            let wake = WAKE.swap(false, Ordering::Relaxed);
            if wake || now >= stop_check {
                if self.rt.stopping() {
                    return Ok(End::Stopped);
                }
                stop_check = now + TICK;
            }
            if now >= housekeeping || wake {
                if self.rt.disabled() {
                    return Ok(End::Delegate);
                }
                if power_stopped() {
                    return Ok(End::Parked);
                }
                if wake && self.collect_barrier()? {
                    return Ok(End::Stopped);
                }
                if !self.rt.wanted() {
                    return Ok(End::Idle);
                }
                if let Some(day) = self.rt.requested_day() {
                    self.rotate(&day)?;
                    for name in ["reattach.request", "reattach.detail"] {
                        let _ = fs::remove_file(self.rt.run.join(name));
                    }
                }
                self.basic.as_mut().unwrap().tick_periodic();
                self.detail_sync()?;
                if regular(&self.rt.root.join("session")) && crate::ctl::dev_on()
                    && !self.rt.stopping()
                {
                    self.tbt.get_or_insert_with(|| tbt::Shadow::start(&self.seg.dir));
                } else {
                    self.tbt.take();
                }
                housekeeping = now + Duration::from_secs(1);
            }
            if now >= heartbeat {
                // 준비 알림을 본 직후 수집을 요청할 수 있다. 이번 주기의
                // 로그 정리 잠금이 풀린 뒤에만 새 심박을 게시한다.
                if !auxiliary::space(self.rt, &self.seg.dir)? {
                    return Ok(End::LowSpace);
                }
                self.seg.beat(self.rt)?;
                heartbeat = now + Duration::from_secs(60);
            }
            let wait = stop_check.saturating_duration_since(Instant::now());
            match self.pump.rx.recv_timeout(wait) {
                Ok(frame) => self.forward(&frame?)?,
                Err(RecvTimeoutError::Timeout) => (),
                Err(RecvTimeoutError::Disconnected) => return Err(io::Error::other("logger EOF")),
            }
        }
    }
    fn drain(&mut self) -> io::Result<()> {
        let deadline = Instant::now() + DRAIN;
        crate::foreground_climate();
        self.pump.stop();
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err(io::ErrorKind::TimedOut.into());
            }
            match self.pump.rx.recv_timeout(remaining) {
                Ok(frame) => self.forward(&frame?)?,
                Err(RecvTimeoutError::Disconnected) => return Ok(()),
                Err(RecvTimeoutError::Timeout) => return Err(io::ErrorKind::TimedOut.into()),
            }
        }
    }
}

fn segment(
    owner: &Owner<'_>,
    mut seg: auxiliary::Segment,
    pipe: bool,
    skip: &str,
    detail_skip: String,
) -> io::Result<End> {
    let rt = owner.rt;
    let pcm = pcm::start(&seg.dir)?;
    seg.floor = if skip.is_empty() {
        format!("{}|0", seg.floor)
    } else {
        skip.into()
    };
    seg.metadata(rt, true)?;
    let source =
        Source::open(pipe).or_else(|err| if pipe { Err(err) } else { Source::open(true) })?;
    let boundary = Boundary::new(&format!("{}:{}:{}", rt.boot, seg.name, std::process::id()));
    boundary.write()?;
    let pump = source.start(Zone::system())?;
    let detail_boundary =
        Boundary::new(&format!("{}:{}:{}", rt.boot, seg.name, std::process::id()));
    let mut active = Active {
        rt,
        owner,
        seg,
        boundary,
        pump,
        resume: !skip.is_empty(),
        basic: None,
        detail: None,
        detail_boundary: Some(detail_boundary),
        detail_skip,
        conn: None,
        sampler: None,
        pcm: Some(pcm),
        tbt: None,
    };
    active.start_basic(skip, [false; 2])?;
    let result = active.collect();
    if matches!(result, Ok(End::Parked)) {
        crate::logd::set_detail_cache_parked(true);
        active.pump.stop();
        active.stop_workers();
    }
    let drained = if active.basic.is_some() {
        active.drain()
    } else {
        Ok(())
    };
    let closed = if active.basic.is_some() { active.finish_segment() } else { Ok(()) };
    let unpublished = owner.unpublish("dfilter.pid");
    atomic(
        &rt.run.join("stop.wall"),
        format!("{} {}\n", rt.boot, &rt.now()[..14]).as_bytes(),
    )?;
    drained.and(closed).and(unpublished)?;
    let request = read(&rt.run.join("stop.request"));
    if result.is_ok() && rt.stopping() && !request.trim_end().is_empty() {
        atomic(&rt.run.join("drain.ack"), format!("{} {}", request.trim_end(), owner.id).as_bytes())?;
    }
    result
}
fn supervise(rt: &Runtime, owner: &Owner<'_>, pipe: bool) -> io::Result<End> {
    detail_mode(rt, false)?;
    if let Some(reason) = until_ready(rt, owner)? {
        return Ok(reason);
    }
    for f in ["reattach.request", "reattach.detail"] {
        let _ = fs::remove_file(rt.run.join(f));
    }
    if rt.stopping() {
        return Ok(End::Stopped);
    }
    if rt.disabled() {
        return Ok(End::Delegate);
    }
    let paused = rt.run.join("power.paused");
    let fresh = read(&paused) == rt.boot;
    let continuation = !fresh && (read(&rt.run.join("stop.wall")).starts_with(&format!("{} ", rt.boot))
        || rt.run.join("lock/resume").is_file());
    let saved = |name| -> String {
        let record = read(&rt.run.join(name));
        let Some((boot, stamp)) = record.trim_end().split_once(' ') else {
            return String::new();
        };
        if continuation && boot == rt.boot {
            stamp.to_owned()
        } else {
            String::new()
        }
    };
    let skip = saved("last.stamp");
    let detail_skip = saved("last.detail.stamp");
    if !auxiliary::space(rt, Path::new(""))? {
        return Ok(End::LowSpace);
    }
    if rt.stopping() || rt.disabled() {
        return Ok(End::Stopped);
    }
    if !rt.wanted() {
        return Ok(End::Idle);
    }
    if power_stopped() {
        return Ok(End::Parked);
    }
    if fresh {
        // An intentional ACC gap is not a logcat drop. No pre-epoch replay.
        remove_file(&rt.run.join("stop.wall"))?;
        remove_file(&paused)?;
    }
    crate::logd::set_detail_cache_parked(false);
    rt.state("running")?;
    if property("persist.danpung.log") != "1" && !rt.collecting() {
        prop::set("persist.danpung.log", "1")?;
    }
    segment(
        owner,
        auxiliary::Segment::create(rt)?,
        pipe,
        &skip,
        detail_skip,
    )
}
fn run_owned(owner: &Owner<'_>, pipe: bool) -> io::Result<End> {
    let rt = owner.rt;
    crate::background_health();
    let mut result = supervise(rt, owner, pipe);
    if rt.stopping() {
        match &result {
            Err(e) if e.kind() == io::ErrorKind::TimedOut => {
                // 요청된 정지로 부팅 퓨즈를 태우지 않는다. 유실 가능성은 원장에
                // 명시하고 필터가 쓰지 않은 *.done은 만들지 않는다.
                storage::mark(rt, "drain_timeout", "filter_done=0")?;
                result = Ok(End::Stopped);
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => result = Ok(End::Stopped),
            _ => (),
        }
    }
    if matches!(result, Ok(End::Superseded)) || read(&rt.run.join("logd.pid")) != owner.id {
        return Ok(End::Superseded);
    }
    detail_mode(rt, false)?;
    let end = match result {
        Ok(end) => end,
        Err(e) => {
            rt.state("failed_segment")?;
            return Err(e);
        }
    };
    if end == End::Parked {
        crate::logd::settle_detail_cache();
        atomic(&rt.run.join("power.paused"), rt.boot.as_bytes())?;
        if property("persist.danpung.log") != "0" {
            prop::set("persist.danpung.log", "0")?;
        }
    }
    if end == End::Idle
        && property("persist.danpung.lane.log") != "1"
        && property("persist.danpung.log") != "0"
    {
        prop::set("persist.danpung.log", "0")?;
    }
    rt.state(end.state())?;
    Ok(end)
}
fn service(pipe: bool) -> io::Result<i32> {
    unsafe { umask(0o077) };
    let rt = Runtime::new()?;
    if rt.disabled() {
        detail_mode(&rt, false)?;
        return Ok(0);
    }
    let Some(owner) = Owner::acquire(&rt)? else {
        return Ok(0);
    };
    loop {
        let mut end = run_owned(&owner, pipe)?;
        // Retain the flock and logd identity without readers, samplers or
        // periodic writes. A parked owner cannot take the idle restart path.
        if end == End::Parked {
            loop {
                if read(&rt.run.join("logd.pid")) != owner.id {
                    return Ok(0);
                }
                if rt.stopping() || rt.disabled() {
                    end = End::Stopped;
                    break;
                }
                if !rt.wanted() {
                    end = End::Idle;
                    break;
                }
                if property("sys.danpung.accstop") == "0" {
                    break;
                }
                thread::sleep(Duration::from_secs(1));
            }
            if end == End::Parked {
                continue;
            }
            rt.state(end.state())?;
        }
        // idle 게시까지 들어온 start를 인수한다. 그 뒤의 start는 ctl이 소유권 해제를 기다린다.
        if end == End::Idle && !rt.stopping() && rt.wanted() {
            rt.state("starting")?;
            continue;
        }
        return Ok(match end {
            End::Unsupported => 64,
            End::Delegate => 0,
            _ => 0,
        });
    }
}
pub(crate) fn run(args: &[String]) -> i32 {
    if args == ["--probe"] {
        return logger::probe();
    }
    let mut args = args.iter().map(String::as_str);
    if args.next() != Some("supervise") {
        return 64;
    }
    let (mut svc, mut pipe) = (false, false);
    while let Some(arg) = args.next() {
        match arg {
            "--svc" if !svc && args.next() == Some("logd.sh") => svc = true,
            "--pipe-logcat" if !pipe => pipe = true,
            _ => return 64,
        }
    }

    service(pipe).unwrap_or(1)
}

const IAP2: [&str; 4] = [
    "persist.iap2.debug.dbg",
    "persist.iap2.debug.data",
    "persist.iap2.dbg.control",
    "persist.iap2.data.control",
];

fn remove_file(file: &Path) -> io::Result<()> {
    match fs::remove_file(file) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        result => result,
    }
}

fn detail_lock() -> io::Result<File> {
    let lock = OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .mode(0o600)
        .custom_flags(crate::ctl::NOFOLLOW)
        .open(path("/data/nemesis/danpung-log/run/iap2.lock"))?;
    if unsafe { flock(lock.as_raw_fd(), 2) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(lock)
}

pub(crate) fn raw_off() -> io::Result<()> {
    let _lock = detail_lock()?;
    remove_file(&path("/data/nemesis/danpung-control/aaraw.on"))
}

fn detail_mode(rt: &Runtime, enable: bool) -> io::Result<()> {
    // Serialize ctl stop, dev-off and supervisor startup. Record ownership
    // before the persistent property writes for interrupted-session recovery.
    let _lock = detail_lock()?;
    let marker = rt.run.join("iap2.touched");
    let flag = rt.control.join("aaraw.on");
    if enable && !rt.stopping() && rt.wanted() {
        let raw = rt.raw_requested();
        if !raw {
            remove_file(&flag)?;
        }
        atomic(&marker, b"1\n")?;
        File::open(&marker)?.sync_all()?;
        File::open(&rt.run)?.sync_all()?;
        for key in IAP2 {
            if property(key) != "t" {
                prop::set(key, "t")?;
            }
        }
        if raw {
            atomic(&flag, b"on\n")?;
            fs::set_permissions(flag, fs::Permissions::from_mode(0o644))
        } else {
            Ok(())
        }
    } else {
        let saved = rt.run.join("iap2.saved");
        let touched = [flag.as_path(), marker.as_path(), saved.as_path()]
            .into_iter()
            .any(|file| file.symlink_metadata().is_ok());
        if !touched {
            return Ok(());
        }
        remove_file(&flag)?;
        let mut result = Ok(());
        for key in IAP2 {
            if property(key) != "f" {
                result = result.and(prop::set(key, "f"));
            }
        }
        result?;
        remove_file(&saved)?;
        remove_file(&marker)
    }
}
pub(crate) fn detail_off() -> io::Result<()> {
    detail_mode(&Runtime::new()?, false)
}
