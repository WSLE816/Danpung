// SPDX-License-Identifier: GPL-3.0-or-later
//! Linux 호스트의 연결 기록 워커. 생산자는 숫자 사건을 고정 크기 링에 한 번만 넣는다.

use crate::link_v2::{LinkDiagnostics, LinkInput};
use core::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use d_kitkat_rt::MultiChannelRing;
use std::{
    collections::HashMap,
    format,
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    os::{
        fd::AsRawFd,
        unix::fs::{MetadataExt, OpenOptionsExt},
    },
    path::{Component, Path, PathBuf},
    sync::{mpsc, Arc, Mutex, OnceLock, Weak},
    thread::{self, JoinHandle},
    time::Duration,
    vec::Vec,
};

const RECORD: &str = "danpung-cpc.link";
const PREVIOUS: &str = "danpung-cpc.link.prev";
const ROW_BYTES: usize = 768;
const CAPACITY: usize = 256;
const INTERVAL: Duration = Duration::from_millis(100);
const NOFOLLOW: i32 = if cfg!(target_arch = "arm") {
    0o100000
} else {
    0o400000
};
const DIRECTORY: i32 = if cfg!(target_arch = "arm") {
    0o40000
} else {
    0o200000
};
static TEMP_ID: AtomicU64 = AtomicU64::new(0);

struct Shared {
    // 단일 큐에서 수락된 순서대로 종료·화면·제어 사건을 함께 처리한다.
    ring: MultiChannelRing<(LinkInput, u32), CAPACITY, 1>,
    stopping: AtomicBool,
    failures: AtomicU32,
}

pub struct LinkWorker {
    shared: Arc<Shared>,
    thread: Option<JoinHandle<io::Result<()>>>,
}

impl LinkWorker {
    /// 파일 시스템 준비와 오류 보고가 필요한 수명주기 호출이다.
    pub fn start(directory: &Path, generation: i32) -> io::Result<Self> {
        let state = LinkDiagnostics::new(generation).ok_or(io::ErrorKind::InvalidInput)?;
        let directory = directory.to_path_buf();
        let shared = Arc::new(Shared {
            ring: MultiChannelRing::new(),
            stopping: AtomicBool::new(false),
            failures: AtomicU32::new(0),
        });
        let handle = Arc::clone(&shared);
        let (ready, wait) = mpsc::sync_channel(1);
        let thread = thread::Builder::new()
            .name("cp-link".into())
            .spawn(move || {
                let mut output = match Output::open(&directory, generation) {
                    Ok(output) => output,
                    Err(e) => {
                        let _ = ready.send(Err(e));
                        return Ok(());
                    }
                };
                if ready.send(Ok(())).is_err() {
                    return Ok(());
                }
                run(&handle, &mut output, state)
            })?;
        match wait.recv() {
            Ok(Ok(())) => Ok(Self {
                shared,
                thread: Some(thread),
            }),
            failed => {
                let _ = thread.join();
                match failed {
                    Ok(Err(e)) => Err(e),
                    _ => Err(io::Error::other("진단 워커 초기화 중단")),
                }
            }
        }
    }

    /// 가득 찼거나 다른 생산자가 쓰는 중이면 즉시 false를 반환한다.
    pub fn submit(&self, event: LinkInput, at: u32) -> bool {
        self.shared.ring.try_push(0, (event, at)).is_ok()
    }

    pub fn drops(&self) -> u32 {
        self.shared.ring.drops()
    }

    pub fn write_failures(&self) -> u32 {
        self.shared.failures.load(Ordering::Relaxed)
    }

    /// 수락된 사건을 모두 반영하고 마지막 파일 게시 결과를 반환한다.
    pub fn shutdown(mut self) -> io::Result<()> {
        self.finish()
    }

    fn finish(&mut self) -> io::Result<()> {
        if let Some(thread) = self.thread.take() {
            self.shared.stopping.store(true, Ordering::Release);
            thread.thread().unpark();
            thread
                .join()
                .map_err(|_| io::Error::other("진단 워커 중단"))??;
        }
        Ok(())
    }
}

impl Drop for LinkWorker {
    fn drop(&mut self) {
        let _ = self.finish();
    }
}

fn run(shared: &Shared, output: &mut Output, mut state: LinkDiagnostics) -> io::Result<()> {
    let mut reader = shared
        .ring
        .try_reader()
        .ok_or(io::ErrorKind::AlreadyExists)?;
    let mut dirty = false;
    let mut time = 0;
    loop {
        // shutdown은 생산자 대여가 끝난 뒤에만 호출된다. stop을 먼저 읽고 링을 비운다.
        let stopping = shared.stopping.load(Ordering::Acquire);
        for _ in 0..CAPACITY {
            let Some((_, (event, at))) = reader.pop() else {
                break;
            };
            dirty |= event.apply(&mut state, at);
            time = at;
        }
        if dirty || (stopping && state.final_evidence()) {
            match output.snapshot(&state, time) {
                Ok(()) => dirty = false,
                Err(e) => {
                    shared.failures.fetch_add(1, Ordering::Relaxed);
                    if stopping {
                        return Err(e);
                    }
                }
            }
        }
        if stopping {
            return Ok(());
        }
        thread::park_timeout(INTERVAL);
    }
}

fn descriptor_path(dir: &File) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", dir.as_raw_fd()))
}

type FileId = (u64, u64);
type GroupHandle = Arc<Mutex<Group>>;
static GROUPS: OnceLock<Mutex<HashMap<FileId, Weak<Mutex<Group>>>>> = OnceLock::new();

#[derive(Default, Clone, Copy)]
struct Writer {
    token: u64,
    generation: i32,
    published: Option<FileId>,
    stale_link: Option<FileId>,
}

struct Group {
    dir: File,
    slots: [Writer; 2], // 현재와 직전 세대. 더 오래된 생산자의 사건은 폐기한다.
}

struct Output {
    group: GroupHandle,
    token: u64,
}

impl Output {
    fn snapshot(&mut self, state: &LinkDiagnostics, at: u32) -> io::Result<()> {
        let mut row = [0; ROW_BYTES];
        let len = state.encode(at, &mut row).ok_or(io::ErrorKind::InvalidData)?;
        let mut group = self.group.lock().map_err(|_| io::ErrorKind::Other)?;
        let Some(index) = group.slots.iter().position(|slot| slot.token == self.token) else {
            return Ok(());
        };
        let base = descriptor_path(&group.dir);
        let name = if index == 0 { RECORD } else { PREVIOUS };
        let slot = group.slots.get_mut(index).ok_or(io::ErrorKind::InvalidData)?;
        slot.replace(&base, name, row.get(..len).ok_or(io::ErrorKind::InvalidData)?)
    }

    fn open(directory: &Path, generation: i32) -> io::Result<Self> {
        if directory.as_os_str().is_empty() {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let open_dir = |path: &Path| {
            OpenOptions::new()
                .read(true)
                .custom_flags(NOFOLLOW | DIRECTORY)
                .open(path)
        };
        let mut dir = open_dir(Path::new(if directory.is_absolute() { "/" } else { "." }))?;
        for part in directory.components() {
            match part {
                Component::RootDir | Component::CurDir => {}
                Component::Normal(name) => dir = open_dir(&descriptor_path(&dir).join(name))?,
                _ => return Err(io::ErrorKind::InvalidInput.into()),
            }
        }
        let meta = dir.metadata()?;
        let key = (meta.dev(), meta.ino());
        let mut groups = GROUPS.get_or_init(Mutex::default).lock().map_err(|_| io::ErrorKind::Other)?;
        groups.retain(|_, value| value.strong_count() != 0);
        let group = if let Some(group) = groups.get(&key).and_then(Weak::upgrade) {
            group
        } else {
            dir.try_lock()?;
            let group = Arc::new(Mutex::new(Group { dir, slots: [Writer::default(); 2] }));
            groups.insert(key, Arc::downgrade(&group));
            group
        };
        let token = TEMP_ID.fetch_add(1, Ordering::Relaxed).wrapping_add(1);
        {
            let mut g = group.lock().map_err(|_| io::ErrorKind::Other)?;
            if g.slots.iter().any(|slot| slot.generation == generation) {
                return Err(io::ErrorKind::AlreadyExists.into());
            }
            let base = descriptor_path(&g.dir);
            let record = base.join(RECORD);
            // 사라진 이전 프로세스가 남긴 링크 자체만 첫 게시 시 원자 교체한다.
            // 실행 중 교체된 경로나 디렉터리·다른 일반 파일은 계속 거부한다.
            let stale_link = match fs::symlink_metadata(&record) {
                Ok(meta) if g.slots[0].token == 0 && meta.file_type().is_symlink() =>
                    Some((meta.dev(), meta.ino())),
                Ok(_) => None,
                Err(e) if e.kind() == io::ErrorKind::NotFound => None,
                Err(e) => return Err(e),
            };
            if stale_link.is_none() && valid_record(&record)? {
                let previous = base.join(PREVIOUS);
                valid_record(&previous)?;
                fs::rename(record, previous)?;
            }
            let mut previous = g.slots[0];
            // 이전 슬롯의 첫 진단이 뒤늦게 도착하면 기존의 검사된 .prev 기록만 교체한다.
            // 진단 없이 슬롯을 떠나면 이전 파일을 그대로 둔다.
            if previous.token != 0 {
                let dest = base.join(PREVIOUS);
                previous.stale_link = None;
                previous.published = if valid_record(&dest)? {
                    let meta = fs::symlink_metadata(dest)?;
                    Some((meta.dev(), meta.ino()))
                } else { None };
            }
            g.slots = [Writer { token, generation, published: None, stale_link }, previous];
        }
        Ok(Self { group, token })
    }
}

impl Writer {
    fn replace(&mut self, base: &Path, name: &str, row: &[u8]) -> io::Result<()> {
        let dest = base.join(name);
        match fs::symlink_metadata(&dest) {
            Ok(meta) => {
                let id = Some((meta.dev(), meta.ino()));
                let ours = meta.is_file() && self.published == id;
                let stale = meta.file_type().is_symlink() && self.stale_link == id;
                if !ours && !stale { return Err(io::ErrorKind::InvalidData.into()); }
            }
            Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e),
            _ => {}
        }
        for _ in 0..32 {
            let id = TEMP_ID.fetch_add(1, Ordering::Relaxed);
            let temp = base.join(format!(".{RECORD}.{}.{id}.tmp", std::process::id()));
            let mut file = match OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .custom_flags(NOFOLLOW)
                .open(&temp)
            {
                Ok(file) => file,
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(e) => return Err(e),
            };
            let result = (|| {
                file.write_all(row)?;
                let meta = file.metadata()?;
                fs::rename(&temp, &dest)?;
                self.published = Some((meta.dev(), meta.ino()));
                self.stale_link = None;
                Ok(())
            })();
            if result.is_err() {
                let _ = fs::remove_file(temp);
            }
            return result;
        }
        Err(io::ErrorKind::AlreadyExists.into())
    }
}

/// 이전 기록은 알려진 필드가 정확히 한 번씩 있는 LF 정수 파일만 보존한다.
fn valid_record(path: &Path) -> io::Result<bool> {
    let mut file = match OpenOptions::new()
        .read(true)
        .custom_flags(NOFOLLOW | 0o4000)
        .open(path)
    {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(false),
        Err(e) => return Err(e),
    };
    if !file.metadata()?.is_file() {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut data = Vec::new();
    Read::by_ref(&mut file)
        .take((ROW_BYTES as u64).saturating_add(1))
        .read_to_end(&mut data)?;
    if crate::link_v2::valid_record(&data) { Ok(true) } else { Err(io::ErrorKind::InvalidData.into()) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::link_v2::{EndCause, RequestFamily};
    use std::os::unix::fs::{symlink, PermissionsExt};

    struct Directory(PathBuf);

    impl Directory {
        fn new() -> io::Result<Self> {
            loop {
                let id = TEMP_ID.fetch_add(1, Ordering::Relaxed);
                let dir =
                    std::env::temp_dir().join(format!("dcp-worker-{}-{id}", std::process::id()));
                match fs::create_dir(&dir) {
                    Ok(()) => return Ok(Self(dir)),
                    Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                    Err(e) => return Err(e),
                }
            }
        }
    }

    impl Drop for Directory {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn concurrent_submitters_account_for_refusals_and_drain_before_close() -> io::Result<()> {
        let dir = Directory::new()?;
        let worker = LinkWorker::start(&dir.0, 1)?;
        assert!(LinkWorker::start(&dir.0, 1).is_err());
        let accepted = AtomicU32::new(0);
        thread::scope(|scope| {
            for _ in 0..4 {
                scope.spawn(|| {
                    for time in 1..=2_000 {
                        if worker.submit(LinkInput::Grace(1), time) {
                            accepted.fetch_add(1, Ordering::Relaxed);
                        }
                    }
                });
            }
        });
        let delivered = accepted.load(Ordering::Relaxed);
        assert!(delivered > 0);
        assert_eq!(delivered.checked_add(worker.drops()), Some(8_000));
        worker.shutdown()?;
        let file = dir.0.join(RECORD);
        let row = fs::read_to_string(&file)?;
        assert!(row
            .lines()
            .any(|line| line == format!("grace_try={delivered}")));
        assert_eq!(row.lines().count(), 28);
        assert_eq!(fs::metadata(file)?.permissions().mode() & 0o777, 0o600);
        assert_eq!(fs::read_dir(&dir.0)?.count(), 1);
        Ok(())
    }

    #[test]
    fn observed_times_survive_disk_delay_and_valid_previous_record_rotates() -> io::Result<()> {
        let dir = Directory::new()?;
        let worker = LinkWorker::start(&dir.0, 1)?;
        assert!(worker.submit(LinkInput::Request(RequestFamily::Http), 9));
        assert!(worker.submit(
            LinkInput::End {
                cause: EndCause::StreamTeardown,
                error: 0
            },
            10
        ));
        assert!(worker.submit(
            LinkInput::End {
                cause: EndCause::Disconnect,
                error: -32
            },
            77
        ));
        worker.shutdown()?;
        let row = fs::read_to_string(dir.0.join(RECORD))?;
        assert!(row.contains("first_end=4\n"));
        assert!(row.contains("real_end=1\nreal_end_err=-32\nbg_td_cnt=1\n"));
        assert!(row.contains("dt_http_ms=68\n"));
        let second = LinkWorker::start(&dir.0, 2)?;
        assert_eq!(fs::read_to_string(dir.0.join(PREVIOUS))?, row);
        assert!(!dir.0.join(RECORD).exists());
        assert!(second.submit(LinkInput::LowPower(true), 88));
        second.shutdown()?;
        assert!(!dir.0.join(RECORD).exists());
        assert_eq!(fs::read_to_string(dir.0.join(PREVIOUS))?, row);
        assert_eq!(fs::read_dir(&dir.0)?.count(), 1);
        Ok(())
    }

    #[test]
    fn overlapping_writers_update_only_their_own_generation() -> io::Result<()> {
        let dir = Directory::new()?;
        let first = LinkWorker::start(&dir.0, 1)?;
        let second = LinkWorker::start(&dir.0, 2)?;
        assert!(first.submit(LinkInput::LowPower(true), 10));
        assert!(first.submit(LinkInput::Grace(3),11));
        wait_until(|| fs::read_to_string(dir.0.join(PREVIOUS)).is_ok_and(|s| s.contains("lp_neg=1\n")))?;
        let third = LinkWorker::start(&dir.0, 3)?;
        assert!(first.submit(LinkInput::MainAudio, 20));
        assert!(second.submit(LinkInput::End { cause: EndCause::SessionDied, error: -2 }, 21));
        first.shutdown()?;
        second.shutdown()?;
        third.shutdown()?;
        let previous = fs::read_to_string(dir.0.join(PREVIOUS))?;
        assert!(previous.starts_with("v=2\ngen=2\n") && previous.contains("real_end=2\n"));
        assert!(!dir.0.join(RECORD).exists());
        Ok(())
    }

    #[test]
    fn startup_replaces_stale_leaf_symlink_without_reading_target() -> io::Result<()> {
        let dir = Directory::new()?;
        let sentinel = dir.0.join("private-target");
        fs::write(&sentinel,b"keep")?;
        let link = dir.0.join(RECORD);
        symlink(&sentinel,&link)?;
        let worker = LinkWorker::start(&dir.0, 4)?;
        assert!(worker.submit(LinkInput::End { cause: EndCause::Disconnect, error: -3 }, 35));
        worker.shutdown()?;
        let meta = fs::symlink_metadata(&link)?;
        assert!(meta.is_file() && meta.permissions().mode() & 0o777 == 0o600);
        assert_eq!(fs::read(&sentinel)?,b"keep");
        let text=fs::read_to_string(&link)?;
        assert!(text.starts_with("v=2\ngen=4\n") && text.contains("real_end_err=-3\n"));
        assert!(!dir.0.join(PREVIOUS).exists());
        assert_eq!(fs::read_dir(&dir.0)?.count(),2);
        Ok(())
    }

    #[test]
    fn rejects_directory_and_destination_symlinks_and_preserves_unrelated_files() -> io::Result<()>
    {
        let dir = Directory::new()?;
        let out = dir.0.join("out");
        fs::create_dir(&out)?;
        let link = dir.0.join("linked");
        symlink(&out, &link)?;
        assert!(LinkWorker::start(&link, 1).is_err());
        let sentinel = dir.0.join("sentinel");
        fs::write(&sentinel, b"preserve")?;
        let dest = out.join(RECORD);
        fs::write(&dest, b"unrelated")?;
        assert!(LinkWorker::start(&out, 1).is_err());
        assert_eq!(fs::read(&dest)?, b"unrelated");
        fs::remove_file(&dest)?;
        let worker = LinkWorker::start(&out, 1)?;
        assert!(worker.submit(LinkInput::Grace(3), 1));
        wait_until(|| dest.is_file())?;
        fs::remove_file(&dest)?;
        symlink(&sentinel, &dest)?;
        assert!(worker.submit(LinkInput::Grace(3), 2));
        assert!(worker.shutdown().is_err());
        assert_eq!(fs::read(&sentinel)?, b"preserve");
        assert!(fs::symlink_metadata(&dest)?.file_type().is_symlink());
        assert_eq!(fs::read_dir(out)?.count(), 1);
        Ok(())
    }

    fn wait_until(mut condition: impl FnMut() -> bool) -> io::Result<()> {
        let start = std::time::Instant::now();
        while !condition() {
            if start.elapsed() >= Duration::from_secs(3) {
                return Err(io::ErrorKind::TimedOut.into());
            }
            thread::sleep(Duration::from_millis(2));
        }
        Ok(())
    }

    #[test]
    fn active_worker_retries_failed_write_and_publishes_without_another_event() -> io::Result<()> {
        let dir = Directory::new()?;
        let worker = LinkWorker::start(&dir.0, 9)?;
        let dest = dir.0.join(RECORD);
        let other = dir.0.join("other");
        fs::write(&other, b"preserve")?;
        assert!(worker.submit(LinkInput::Grace(3), 1));
        wait_until(|| dest.is_file())?;
        fs::remove_file(&dest)?;
        symlink(&other, &dest)?;
        assert!(worker.submit(
            LinkInput::Keepalive {
                profile: 3,
                error: 0
            },
            300
        ));
        assert!(worker.submit(LinkInput::Grace(4), 300));
        wait_until(|| worker.write_failures() != 0)?;
        fs::remove_file(&dest)?;
        wait_until(|| valid_record(&dest).unwrap_or(false))?;
        let row = fs::read_to_string(&dest)?;
        assert!(row.contains("ka_prof=3\n"));
        assert!(row.ends_with("dt_ka3_ms=0\n"));
        assert_eq!(fs::read(&other)?, b"preserve");
        worker.shutdown()?;
        assert_eq!(fs::read_dir(&dir.0)?.count(), 2);
        Ok(())
    }
}
