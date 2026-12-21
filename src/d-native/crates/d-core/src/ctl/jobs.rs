// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::{
    io::{BufRead, BufReader, Read, Write},
    os::unix::{io::AsRawFd, net::UnixStream},
    process::Stdio,
    thread,
    time::{Duration, Instant},
};

unsafe extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
    fn fork() -> i32;
    fn setsid() -> i32;
    fn dup2(src: i32, dest: i32) -> i32;
    fn close(fd: i32) -> i32;
    fn _exit(code: i32) -> !;
}
fn token(pid: u32) -> Option<String> {
    // 그룹 리더의 커널 starttime. qemu-user의 /proc/self/stat 에뮬레이션은
    // fork 직후 자식에게 부모의 시작 시각을 보고할 수 있다.
    let stat = fs::read_to_string(format!("/proc/{pid}/task/{pid}/stat")).ok()?;
    let (prefix, fields) = stat.rsplit_once(") ")?;
    if prefix.split_once(" (")?.0 != pid.to_string() {
        return None;
    }
    let mut fields = fields.split_ascii_whitespace();
    if matches!(fields.next()?, "X" | "x" | "Z") {
        return None;
    }
    let start = fields.nth(18)?;
    if !start.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    Some(start.to_owned())
}
pub(crate) fn identity(pid: u32) -> Option<String> {
    Some(format!("{pid} {} {}", token(pid)?, boot()))
}
pub(crate) fn live(line: &str) -> Option<u32> {
    let pid = line.split_ascii_whitespace().next()?.parse::<u32>().ok()?;
    if pid <= 1 || pid > i32::MAX as u32 {
        return None;
    }
    (identity(pid)?.as_str() == line).then_some(pid)
}
pub(crate) fn owned(name: &str) -> Option<u32> {
    live(&first(&runfile(&format!("{name}.pid"))))
}
pub(super) fn filter_live() -> bool {
    owned("filter").is_some() || owned("dfilter").is_some()
}
pub(super) fn detail_live() -> bool {
    owned("detailf").is_some() || owned("ddetailf").is_some()
}
pub(super) fn logger_running() -> bool {
    owned("logd").is_some() || filter_live() || owned("producer").is_some()
}
pub(super) fn signal(name: &str, sig: i32) {
    if let Some(pid) = owned(name) {
        signal_pid(pid, sig);
    }
}
fn signal_pid(pid: u32, sig: i32) {
    if let Ok(id @ 2..) = i32::try_from(pid) {
        // SAFETY: the caller verified the PID token. Never address init or a group.
        unsafe { kill(id, sig) };
    }
}
pub(super) struct Lock {
    dir: PathBuf,
    owner: String,
}
impl Drop for Lock {
    fn drop(&mut self) {
        if first(&self.dir.join("owner")) == self.owner {
            Self::retire(&self.dir);
        }
    }
}
impl Lock {
    fn retire(dir: &Path) {
        let Some(name) = dir.file_name() else { return };
        let gone = dir.with_file_name(format!("{}.gone.{}", name.to_string_lossy(), std::process::id()));
        if fs::rename(dir, &gone).is_ok() {
            let _ = fs::remove_dir_all(gone);
        }
    }
    fn publish(dir: PathBuf) -> io::Result<Self> {
        let pid = std::process::id();
        let owner = identity(pid).ok_or(io::ErrorKind::NotFound)?;
        let name = dir.file_name().ok_or(io::ErrorKind::InvalidInput)?;
        let tmp = dir.with_file_name(format!("{}.{pid}.new", name.to_string_lossy()));
        if tmp.exists() {
            fs::remove_dir_all(&tmp)?
        }
        fs::DirBuilder::new().mode(0o700).create(&tmp)?;
        let publish = (|| {
            atomic(&tmp.join("owner"), format!("{owner}\n").as_bytes(), 0o600)?;
            // toolbox mv treats an existing directory as a destination parent,
            // even when it is empty. Only the eviction protocol removes debris.
            if fs::symlink_metadata(&dir).is_ok() {
                return Err(io::ErrorKind::AlreadyExists.into());
            }
            fs::rename(&tmp, &dir).map_err(|e| {
                if dir.exists() {
                    io::ErrorKind::AlreadyExists.into()
                } else {
                    e
                }
            })?;
            if first(&dir.join("owner")) != owner {
                return Err(io::ErrorKind::AlreadyExists.into());
            }
            Ok(Self { dir, owner })
        })();
        if publish.is_err() {
            let _ = fs::remove_dir_all(tmp);
        }
        publish
    }
    pub(super) fn take() -> Result<Self, &'static str> {
        let dir = runfile("lock");
        let evict = runfile("lock.evict");
        let mut blank = 0;
        for i in 0..9 {
            match Self::publish(dir.clone()) {
                Ok(lock) => return Ok(lock),
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => (),
                Err(_) => return Err("기록 폴더에 쓸 수 없습니다. /data 상태를 확인하세요."),
            }
            let old = first(&dir.join("owner"));
            if old.is_empty() {
                blank += 1
            } else {
                blank = 0
            }
            if !old.is_empty() && live(&old).is_some() {
                if i >= 2 {
                    break;
                }
            } else if !old.is_empty() || blank >= 3 {
                if let Ok(_guard) = Self::publish(evict.clone()) {
                    if dir.is_dir() && old == first(&dir.join("owner")) {
                        Self::retire(&dir);
                        continue;
                    }
                } else {
                    let dead = first(&evict.join("owner"));
                    if evict.is_dir()
                        && (i >= 2 || !dead.is_empty())
                        && live(&dead).is_none()
                        && dead == first(&evict.join("owner"))
                    {
                        Self::retire(&evict);
                    }
                }
            }
            thread::sleep(Duration::from_secs(1));
        }
        Err("다른 기록 작업이 진행 중입니다. 끝난 뒤 다시 실행하세요.")
    }
}
pub(super) struct Job {
    pub kind: String,
    pub state: String,
    pub rc: String,
    pub unread: bool,
    repair: Option<livepatch::RepairCheck>,
}
impl Job {
    pub fn is_running_pattern(&self) -> bool {
        self.state == "running" && self.kind == "pattern"
    }
}
pub(super) fn job() -> Job {
    let read = || {
        first(&runfile("job.state"))
            .split_whitespace()
            .map(str::to_owned)
            .collect::<Vec<_>>()
    };
    let mut row = read();
    let mut job = Job {
        kind: "-".into(),
        state: "none".into(),
        rc: "0".into(),
        unread: false,
        repair: None,
    };
    if row.len() < 2 || !matches!(&*row[1], "running" | "done") {
        return job;
    }
    job.kind = row[0].clone();
    job.state = row[1].clone();
    job.rc = row.get(2).cloned().unwrap_or_default();
    if job.state == "running" && owned("job").is_none() {
        let retry = read();
        if retry.len() >= 3
            && row.first() == retry.first()
            && row.get(3) == retry.get(3)
            && retry[1] == "done"
        {
            job.state = "done".into();
            job.rc = retry[2].clone();
            row = retry;
        } else {
            job.state = "lost".into()
        }
    }
    // A previous boot's completed repair cannot vouch for the mounts
    // visible after reboot. Older receipts omit these fields altogether.
    if job.kind == "livepatch-repair"
        && job.state == "done"
        && job.rc == "0"
        && row.get(3).is_some_and(|id| *id == boot())
    {
        job.repair = row.get(4..).and_then(livepatch::RepairCheck::parse);
    }
    job.unread = job.state != "running" && !runfile("job.read").exists();
    job
}
pub(super) fn status() {
    let j = job();
    replyln!("job={}\nkind={}\nrc={}", j.state, j.kind, j.rc);
    if let Some(check) = j.repair {
        replyln!("repair_status={}\nrepair_live={}/{}", check.status, check.live, check.total);
    }
    let p = runfile("job.out");
    if !regular(&p) {
        return;
    }
    if let Ok(file) = fs::File::open(p) {
        let mut tail = std::collections::VecDeque::with_capacity(24);
        let mut reader = BufReader::new(file);
        let mut line = Vec::new();
        while reader.read_until(b'\n', &mut line).unwrap_or(0) > 0 {
            if line.last() != Some(&b'\n') {
                break;
            }
            if tail.len() == 24 {
                tail.pop_front();
            }
            tail.push_back(std::mem::take(&mut line));
        }
        let out = io::stdout();
        let mut lock = out.lock();
        for line in tail {
            crate::output::track(lock.write_all(b"out=").and_then(|_| lock.write_all(&line)));
        }
    }
}
pub(super) fn mark_read() {
    if matches!(&*job().state, "done" | "lost") {
        let _ = atomic(&runfile("job.read"), b"", 0o600);
    }
}
fn detach(keep: i32) -> io::Result<()> {
    // SAFETY: only called in the detached job child before starting workers.
    if unsafe { setsid() } < 0 {
        return Err(io::Error::last_os_error());
    }
    let null = fs::OpenOptions::new()
        .read(true)
        .write(true)
        .open("/dev/null")?;
    for fd in 0..3 {
        // SAFETY: the live null handle replaces fds 0..2 before the child starts work.
        if unsafe { dup2(null.as_raw_fd(), fd) } < 0 {
            return Err(io::Error::last_os_error());
        }
    }
    drop(null);
    let fds: Vec<i32> = fs::read_dir("/proc/self/fd")?
        .flatten()
        .filter_map(|e| e.file_name().to_str()?.parse().ok())
        .collect();
    for fd in fds {
        if fd > 2 && fd != keep {
            // SAFETY: this single-threaded child has closed the /proc iterator. Only
            // inherited fds remain here, except for the explicitly retained handoff socket.
            unsafe {
                close(fd);
            }
        }
    }
    Ok(())
}
pub(super) fn ready_stop() -> io::Result<()> {
    let native = owned("dfilter");
    let caller = identity(std::process::id()).ok_or(io::ErrorKind::NotFound)?;
    atomic(&runfile("stop.request"), format!("{caller}\n").as_bytes(), 0o600)?;
    for pid in ["filter", "detailf"]
        .into_iter()
        .filter_map(owned)
        .chain(native)
    {
        if let Ok(mut f) = fs::OpenOptions::new()
            .append(true)
            .open(path("/dev/cpuctl/apps/tasks"))
        {
            let _ = writeln!(f, "{pid}");
        }
        crate::sys::process::priority(pid, 0);
    }
    for name in PRODUCERS {
        signal(name, 15)
    }
    Ok(())
}

pub(super) fn collect_stop() -> io::Result<Option<String>> {
    remove(&runfile("drain.ack"))?;
    let native = owned("logd").filter(|&pid| owned("dfilter") == Some(pid)).and_then(identity);
    ready_stop()?;
    Ok(native.map(|native| format!("{} {native}", first(&runfile("stop.request")))))
}

pub(super) fn check_collect_drain(proof: Option<&str>) -> io::Result<()> {
    if let Some(proof) = proof {
        if first(&runfile("drain.ack")) != proof {
            return Err(io::Error::other("기록 필터의 드레인 완료를 확인하지 못했습니다."));
        }
    }
    let writers = app_writers()?;
    for writer in &writers {
        let descriptors = fs::read_dir(format!("/proc/{}/fd", writer.pid))?;
        for descriptor in descriptors {
            match fs::read_link(descriptor?.path()) {
                Ok(path) if path.file_name().is_some_and(|name| name.as_encoded_bytes().starts_with(b"danpung-lane.log")) => {
                    return Err(io::Error::other("앱의 기록 파일이 아직 열려 있습니다."));
                }
                Ok(_) => (),
                Err(e) if e.kind() == io::ErrorKind::NotFound => (),
                Err(e) => return Err(e),
            }
        }
    }
    if app_writers()? != writers {
        return Err(io::Error::other("기록을 닫는 동안 앱 프로세스가 교체되었습니다."));
    }
    Ok(())
}
const PRODUCERS: [&str; 9] = [
    "logd", "producer", "detailp", "connsnap", "conndump", "connsvc", "pcm", "sampler", "dump",
];
pub(super) fn stop_idle_logger() -> io::Result<()> {
    if !logger_running() {
        return crate::supervisor::detail_off();
    }
    ready_stop()?;
    if drain_writers() == 0 {
        Ok(())
    } else {
        Err(io::Error::other("logger drain"))
    }
}
pub(super) fn capture_value(requested: bool) -> &'static str {
    if requested && !crate::supervisor::power_stopped() { "1" } else { "0" }
}
pub(super) fn capture_requested(requested: bool) -> io::Result<()> {
    let value = capture_value(requested);
    if prop("persist.danpung.log") == value {
        Ok(())
    } else {
        crate::prop::set("persist.danpung.log", value)
    }
}
pub(super) fn end_session() -> io::Result<()> {
    remove(&path(LOG).join("session"))?;
    remove(&runfile("stop.wall"))?;
    crate::sys::process::sync_files();
    capture_requested(prop("persist.danpung.lane.log") == "1" && first(&runfile("paused")) != boot())
}
pub(super) fn drain_writers() -> i32 {
    let start = Instant::now();
    let mut rc = 0;
    // 필터가 닫힌 뒤에도 세그먼트 정리와 stop.wall 기록을 마칠 때까지 감독자가 살아 있다.
    let mut native = None;
    loop {
        let mut active = false;
        let elapsed = start.elapsed();
        for name in PRODUCERS.into_iter().chain(["filter", "detailf"]) {
            let Some(pid) = owned(name) else { continue };
            active = true;
            if name == "logd"
                && native != Some(pid)
                && (owned("dfilter") == Some(pid)
                    || fs::read(format!("/proc/{pid}/comm")).is_ok_and(|v| v == b"DLogd\n"))
            {
                native = Some(pid);
            }
            let supervisor = name == "logd" && Some(pid) == native;
            if elapsed >= Duration::from_secs(20)
                || (!supervisor && PRODUCERS.contains(&name) && elapsed >= Duration::from_secs(3))
            {
                signal_pid(pid, 9);
            }
        }
        if !active {
            break;
        }
        if elapsed >= Duration::from_secs(20) {
            rc = 1;
            break;
        }
        if native.is_none() && elapsed >= Duration::from_secs(15) {
            // 남은 필터에 마지막 종료를 요청하고 미완료 드레인을 작업 결과에 남긴다.
            for name in ["filter", "detailf"] {
                signal(name, 15);
            }
            rc = 1;
            break;
        }
        thread::sleep(Duration::from_millis(40));
    }
    if crate::supervisor::detail_off().is_err() {
        rc = 1;
    }
    if owned("logd").is_none() {
        let _ = remove(&runfile("logd.pid"));
    }
    rc
}

const APP_WRITERS: [(&str, &str); 3] = [
    ("com.google.android.projection.sink", "aa"),
    ("com.daudio.app.dipo", "cp"),
    ("com.mnsoft.navi", "navi"),
];

fn app_dir(package: &str) -> PathBuf {
    path("/data/data").join(package).join("files")
}

fn generation_name(file: &Path) -> Option<(u64, &'static str)> {
    let name = file.file_name()?.to_str()?.strip_prefix("danpung-lane.log.g")?;
    let (digits, suffix) = if let Some(number) = name.strip_suffix(".1") {
        (number, ".1")
    } else {
        (name, "")
    };
    let generation = digits.parse::<u64>().ok()?;
    if generation == 0 || generation.to_string() != digits {
        return None;
    }
    Some((generation, suffix))
}

pub(super) fn app_generation_files(limit: Option<u64>) -> Vec<(PathBuf, String)> {
    let mut out = Vec::new();
    for (package, label) in APP_WRITERS {
        for path in entries(&app_dir(package)) {
            let Some((generation, suffix)) = generation_name(&path) else { continue };
            if limit.is_none_or(|max| generation < max)
                && fs::symlink_metadata(&path).is_ok_and(|m| m.is_file() && m.len() != 0)
            {
                out.push((path, format!("{label}.g{generation}{suffix}.log")));
            }
        }
    }
    out
}

#[derive(PartialEq, Eq)]
struct AppWriter {
    pid: u32,
    start: String,
    package: &'static str,
}

fn app_writers() -> io::Result<Vec<AppWriter>> {
    let mut writers = Vec::new();
    for entry in fs::read_dir("/proc")? {
        let entry = entry?;
        let Some(pid) = entry.file_name().to_str().and_then(|n| n.parse::<u32>().ok()) else {
            continue;
        };
        let command = fs::read(entry.path().join("cmdline")).unwrap_or_default();
        let name = command.split(|&b| b == 0 || b == b':').next().unwrap_or_default();
        if let Some((package, _)) = APP_WRITERS.into_iter().find(|(p, _)| p.as_bytes() == name) {
            let start = token(pid).ok_or(io::ErrorKind::Interrupted)?;
            writers.push(AppWriter { pid, start, package });
        }
    }
    writers.sort_unstable_by_key(|writer| writer.pid);
    Ok(writers)
}

fn app_ack(writer: &AppWriter, expected: &str) -> Option<(u64, u64)> {
    let path = app_dir(writer.package).join(format!("danpung-log-ack.{}", writer.pid));
    if !collect::clean(&path) {
        return None;
    }
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(NOFOLLOW | 0x800) // O_NONBLOCK: app-owned paths can be FIFOs.
        .open(path)
        .ok()?;
    if !file.metadata().is_ok_and(|m| m.is_file() && m.len() < 256) {
        return None;
    }
    let mut row = String::new();
    file.take(256).read_to_string(&mut row).ok()?;
    let fields = row.strip_suffix('\n')?.strip_prefix(expected)?.strip_prefix(' ')?;
    let mut fields = fields.split_ascii_whitespace();
    if fields.next()? != writer.start || token(writer.pid)? != writer.start {
        return None;
    }
    let ack = (fields.next()?.parse().ok()?, fields.next()?.parse().ok()?);
    fields.next().is_none().then_some(ack)
}

pub(super) struct CollectSeal {
    pub last_segment: Option<u64>,
    pub app_files: Vec<(PathBuf, String)>,
}

struct BarrierFiles {
    request: PathBuf,
    ack: PathBuf,
    app_fence: PathBuf,
}

impl Drop for BarrierFiles {
    fn drop(&mut self) {
        let _ = remove(&self.request);
        let _ = remove(&self.ack);
        let _ = remove(&self.app_fence);
    }
}

fn supervisor_ack(path: &Path, request: &str, owner: &str) -> Option<(u64, u64, u64)> {
    let row = first(path);
    let fields = row.strip_prefix(request)?.strip_prefix(' ')?
        .strip_prefix(owner)?.strip_prefix(' ')?;
    let mut fields = fields.split_ascii_whitespace();
    let segment = fields.next()?.strip_prefix('s')?.parse::<u64>().ok()?;
    let main = fields.next()?.parse::<u64>().ok()?;
    let system = fields.next()?.parse::<u64>().ok()?;
    (segment > 0 && main > 0 && system > 0 && fields.next().is_none()).then_some((segment, main, system))
}

pub(super) fn seal_collect(always: bool, session: bool, started: Instant, trace: &mut String) -> io::Result<Option<CollectSeal>> {
    let result = seal_native(always, session, started, trace);
    if matches!(&result, Ok(None)) {
        trace.push_str("BARRIER mode=legacy\n");
    }
    result
}

fn seal_native(always: bool, session: bool, started: Instant, trace: &mut String) -> io::Result<Option<CollectSeal>> {
    let Some(pid) = owned("logd").filter(|&p| owned("dfilter") == Some(p)) else {
        return Ok(None);
    };
    if ["filter", "detailf"].into_iter().any(|name| owned(name).is_some()) {
        return Ok(None);
    }
    let Some(native) = identity(pid) else { return Ok(None) };
    let Ok(writers) = app_writers() else { return Ok(None) };
    let caller = identity(std::process::id()).ok_or(io::ErrorKind::NotFound)?;
    if first(&runfile("lock/owner")) != caller {
        return Ok(None);
    }
    let pointer = path(CONF).join("log-generation");
    let previous = first(&pointer).split_once(' ').and_then(|(first, _)| first.parse::<u64>().ok()).unwrap_or(0);
    let maximum_file = app_generation_files(None).into_iter().filter_map(|(file, _)| generation_name(&file).map(|(generation, _)| generation)).max().unwrap_or(0);
    let generation = previous.max(maximum_file).checked_add(1).ok_or(io::ErrorKind::InvalidData)?;
    if generation > i64::MAX as u64 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mode = if always { "always" } else { "manual" };
    let start = token(std::process::id()).ok_or(io::ErrorKind::NotFound)?;
    let serial = format!("{generation}-{}-{start}", std::process::id());
    let request = format!("{mode}:{serial}");
    let app = format!("{generation} {serial} {mode}");
    let files = BarrierFiles {
        request: runfile("collect.request"),
        ack: runfile("collect.ack"),
        app_fence: path(CONF).join("log-fence"),
    };
    remove(&files.ack)?;
    if !always && session {
        crate::prop::set("persist.danpung.log", "0")?;
    }
    let issued = Instant::now();
    let app_row = format!("{app}\n");
    atomic(&pointer, app_row.as_bytes(), 0o644)?;
    atomic(&files.app_fence, app_row.as_bytes(), 0o644)?;
    let app_deadline = Instant::now() + Duration::from_millis(180);
    let (mut file_writes, mut log_writes);
    loop {
        file_writes = 0u64;
        log_writes = 0u64;
        if writers.iter().all(|writer| {
            let Some((files, logs)) = app_ack(writer, &app) else { return false };
            file_writes = file_writes.saturating_add(files);
            log_writes = log_writes.saturating_add(logs);
            true
        }) {
            break;
        }
        if Instant::now() >= app_deadline {
            return Ok(None);
        }
        thread::sleep(Duration::from_millis(5));
    }
    if app_writers().ok().as_ref() != Some(&writers) || identity(pid).as_deref() != Some(native.as_str()) {
        return Ok(None);
    }
    atomic(&files.request, format!("{request} {caller}\n").as_bytes(), 0o600)?;
    let barrier_deadline = Instant::now() + Duration::from_millis(200);
    signal_pid(pid, 10);
    while Instant::now() < barrier_deadline {
        if let Some((segment, main, system)) = supervisor_ack(&files.ack, &request, &native) {
            if app_writers().ok().as_ref() != Some(&writers)
                || (always && (identity(pid).as_deref() != Some(native.as_str()) || owned("dfilter") != Some(pid)))
            {
                return Ok(None);
            }
            let mut app_files = state::own_files();
            app_files.retain(|(p, _)| generation_name(p).is_none());
            app_files.extend(app_generation_files(Some(generation)));
            trace.push_str(&format!("BARRIER mode=ack generation={generation} writers={} main_seq={main} system_seq={system} file_seq_sum={file_writes} log_seq_sum={log_writes} at_ms={} elapsed_ms={}\n",
                writers.len() + 1, started.elapsed().as_millis(), issued.elapsed().as_millis()));
            return Ok(Some(CollectSeal { last_segment: Some(segment), app_files }));
        }
        thread::sleep(Duration::from_millis(5));
    }
    Ok(None)
}

fn drain() -> i32 {
    let rc = drain_writers();
    let session = path(LOG).join("session");
    if prop("persist.danpung.lane.log") == "1" {
        if remove(&session)
            .and_then(|_| {
                atomic(
                    &runfile("paused"),
                    format!("{}\n", boot()).as_bytes(),
                    0o600,
                )
            })
            .and_then(|_| capture_requested(false))
            .is_err()
        {
            return 1;
        }
    } else if session.is_file() && end_session().is_err() {
        return 1;
    }
    rc
}
pub(super) fn launch(mut lock: Lock, args: &[&str]) -> i32 {
    let job_started = Instant::now();
    let Some(&action) = args.first() else { return 1 };
    let kind = if args == ["pattern", "check"] {
        "check"
    } else {
        action
    };
    if owned("job").is_some() {
        return refuse("다른 작업이 진행 중입니다. 끝난 뒤 다시 실행하세요.");
    }
    let Ok((mut parent, mut child)) = UnixStream::pair() else {
        return 1;
    };
    if remove(&runfile("job.read"))
        .and_then(|_| remove(&runfile("pattern.cancel")))
        .and_then(|_| atomic(&runfile("job.out"), b"", 0o600))
        .is_err()
    {
        return refuse("작업 상태를 준비하지 못했습니다.");
    }
    // SAFETY: the control applet is single-threaded at dispatch. The child keeps only
    // its UnixStream, detaches before starting work and terminates with _exit below.
    let pid = unsafe { fork() };
    if pid < 0 {
        return 1;
    }
    if pid == 0 {
        drop(parent);
        let result = (|| -> io::Result<()> {
            detach(child.as_raw_fd())?;
            // Hold the Bridge pipe only until detachment, and acquire ownership
            // of the published directory before the parent releases its handle.
            lock.owner = identity(std::process::id()).ok_or(io::ErrorKind::NotFound)?;
            let out = fs::OpenOptions::new()
                .append(true)
                .custom_flags(NOFOLLOW)
                .open(runfile("job.out"))?;
            // SAFETY: the child exclusively owns both output slots. out stays open for both calls.
            if unsafe { dup2(out.as_raw_fd(), 1) } < 0 || unsafe { dup2(out.as_raw_fd(), 2) } < 0 {
                return Err(io::Error::last_os_error());
            }
            child.write_all(&[1])?;
            let mut ack = [0];
            let accepted = child.read_exact(&mut ack).is_ok() && ack == [1];
            drop(child);
            // 부모가 락을 넘긴 뒤 종료되면 남은 정지 요청도 끝까지 처리한다.
            if first(&lock.dir.join("owner")) != lock.owner {
                return Err(io::ErrorKind::Interrupted.into());
            }
            let mut lock = Some(lock);
            let mut collect_trace = String::new();
            let mut repair = None;
            let rc = if accepted || (action == "stop" && runfile("stop.request").is_file()) {
                match action {
                    "stop" => drain(),
                    "start" => start(),
                    "collect" => {
                        collect_trace = format!(
                            "COLLECT_TRACE v=2\nJOB start_ms=0 dispatch_ms={}\n",
                            job_started.elapsed().as_millis()
                        );
                        collect::run(args.get(1).copied(), job_started, &mut collect_trace)
                    }
                    "livepatch-repair" => {
                        drop(lock.take());
                        let (rc, check) = actions::repair();
                        repair = check;
                        rc
                    }
                    "pattern" => {
                        drop(lock.take());
                        args.get(1).map_or(1, |case| pattern::run(case))
                    }
                    _ => 1,
                }
            } else {
                1
            };
            if !collect_trace.is_empty() {
                let elapsed_ms = job_started.elapsed().as_millis();
                let done = format!("WORKER worker_done=1 elapsed_ms={elapsed_ms} rc={rc}\n");
                collect_trace.push_str(&done);
                let trace = runfile("last-collect-trace.txt");
                // The USB result is final. Save the local trace before publishing job.state.
                let _ = atomic(&trace, collect_trace.as_bytes(), 0o600)
                    .and_then(|_| fs::File::open(&trace)?.sync_all())
                    .and_then(|_| fs::File::open(runfile(""))?.sync_all());
            }
            io::stdout().flush()?;
            let mut done = format!("{kind} done {rc} {}", boot());
            if let Some(check) = repair {
                done.push_str(&format!(" {} {} {}", check.status, check.live, check.total));
            }
            done.push('\n');
            if action == "collect" {
                for prefix in ["ARCHIVE ", "RECLAIM ", "STEP name=ui-ready "] {
                    if let Some(row) = collect_trace.lines().rev().find(|row| row.starts_with(prefix)) {
                        done.push_str(row);
                        done.push('\n');
                    }
                }
            }
            atomic(&runfile("job.state"), done.as_bytes(), 0o600)?;
            if action == "stop" {
                atomic(&runfile("stop.done"), format!("{rc}\n").as_bytes(), 0o600)?;
            }
            remove(&runfile("job.pid"))?;
            Ok(())
        })();
        // SAFETY: end the detached child without running parent exit handlers.
        unsafe { _exit(if result.is_ok() { 0 } else { 1 }) }
    }
    drop(child);
    let result = (|| -> io::Result<()> {
        let mut detached = [0];
        parent.read_exact(&mut detached)?;
        let record = identity(pid as u32).ok_or(io::ErrorKind::NotFound)?;
        remove(&runfile("stop.done"))?;
        atomic(&runfile("job.pid"), format!("{record}\n").as_bytes(), 0o600)?;
        atomic(
            &runfile("job.state"),
            format!("{kind} running 0 {}\n", boot()).as_bytes(),
            0o600,
        )?;
        atomic(
            &lock.dir.join("owner"),
            format!("{record}\n").as_bytes(),
            0o600,
        )?;
        if action == "stop" {
            ready_stop()?;
        }
        parent.write_all(&[1])
    })();
    if result.is_err() {
        return 1;
    }
    replyln!("job=started\njob_kind={kind}");
    0
}
fn parked() -> bool {
    first(&runfile("state")) == "parked"
        && owned("logd").is_some()
        && !runfile("stop.request").exists()
        && crate::supervisor::power_stopped()
}
pub(super) fn report_start(message: &str) {
    if parked() {
        replyln!("차량 전원이 복귀할 때까지 기록을 대기합니다.");
    } else {
        replyln!("{message}");
    }
}
pub(super) fn ensure_service() -> bool {
    const POLL: Duration = Duration::from_millis(200);
    let retiring = || matches!(first(&runfile("state")).as_str(), "idle" | "stopped");
    let started = Instant::now();
    let mut polls = 0;
    if retiring() {
        // 종료 중인 소유자에게 2초를 준다. 같은 PID가 수집에 재진입하면 즉시 성공한다.
        while polls < 10 && owned("logd").is_some() && !filter_live() {
            polls += 1;
            thread::sleep((started + POLL * polls).saturating_duration_since(Instant::now()));
        }
    }
    let mut launcher: Option<std::process::Child> = None;
    let mut retry_at = 0;
    while polls < 40 {
        if filter_live() || parked() {
            return true;
        }
        // idle/stopped 게시 뒤 Owner 해제를 기다리며, 같은 대기 한도 안에서 후임을 시작한다.
        if polls >= retry_at
            && owned("logd").is_none()
            && launcher.as_mut().is_none_or(|child| {
                retiring() && child.try_wait().is_ok_and(|status| status.is_some())
            })
        {
            // 이전 서비스가 flock을 반납하기 직전에 요청을 받아도, 종료 후 다시 인계한다.
            launcher = Command::new(path("/system/xbin/nemesis"))
                .args(["service", "start", "danpung/dp-logd"])
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .ok();
            retry_at = polls + 5;
        }
        polls += 1;
        thread::sleep((started + POLL * polls).saturating_duration_since(Instant::now()));
    }
    filter_live() || parked()
}
pub(super) fn start() -> i32 {
    if with_install_lock(state::raw_off_if_disabled).is_err() {
        return refuse("이전 원본 캡처를 정리하지 못했습니다.");
    }
    let session = path(LOG).join("session");
    if prop("persist.danpung.lane.log") == "1" {
        let _ = remove(&session);
        let _ = remove(&runfile("paused"));
        if !ensure_service() {
            return refuse("기록을 시작하지 못했습니다. 진단 탭의 상태를 누르세요.");
        }
        report_start("상시 기록 모드입니다. 기록 중입니다.");
        return 0;
    }
    if session.is_file() {
        if !ensure_service() {
            return refuse("기록을 다시 시작하지 못했습니다. 진단 탭의 상태를 누르세요.");
        }
        report_start("이미 기록 중입니다.");
        return 0;
    }
    if state::ordinary_unsaved(true) {
        return refuse("저장하지 않은 기록이 있습니다. 먼저 USB에 저장하세요.");
    }
    let wall = Command::new("date")
        .output()
        .ok()
        .map(|o| String::from_utf8_lossy(&o.stdout).trim_end().to_string())
        .unwrap_or_default();
    let body = format!(
        "start_wall={wall}\nstart_uptime={}\nboot_id={}\n",
        up_raw(),
        boot()
    );
    if atomic(&session, body.as_bytes(), 0o600).is_err() {
        return refuse("기록 표식을 쓸 수 없습니다.");
    }
    crate::sys::process::sync_files();
    if state::move_own().is_err() {
        replyln!("주의: 이전 자체 로그 일부를 옮기지 못했습니다.")
    }
    if capture_requested(true).is_err() {
        let _ = end_session();
        return refuse("로그 스위치를 켤 수 없습니다.");
    }
    let _ = atomic(
        &runfile("start.time"),
        format!("{} {}\n", boot(), uptime()).as_bytes(),
        0o600,
    );
    let _ = remove(&runfile("stop.wall"));
    if !ensure_service() {
        let state = first(&runfile("state"));
        if owned("logd").is_some()
            && !state.starts_with("failed")
            && !matches!(
                state.as_str(),
                "low_space" | "idle" | "stopped" | "unsupported" | "restart_limit"
            )
        {
            return refuse("기록 서비스가 시작 중입니다. 잠시 후 상태를 확인하세요.");
        }
        let _ = end_session();
        let _ = remove(&runfile("start.time"));
        return refuse("기록을 시작하지 못했습니다. 진단 탭의 상태를 누르세요.");
    }
    report_start("기록을 시작했습니다. 증상을 재현한 뒤 저장하세요. 재부팅해도 이어서 기록합니다.");
    0
}
