// SPDX-License-Identifier: GPL-3.0-or-later
use super::conn::Group;
use crate::sys::{
    logger::{Readers, RingId, BASIC_TAGS, DETAIL_TAGS},
    tz::Zone,
};
use std::{
    fs::File,
    io::{self, Write},
    os::fd::OwnedFd,
    process::{Command, Stdio},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc::{self, Receiver},
        Arc, Mutex,
    },
    thread::{self, JoinHandle},
};

pub(super) struct Frame {
    pub ring: RingId,
    pub basic: bool,
    pub detail: bool,
    pub line: Vec<u8>,
    pub epoch: Option<(i32, Vec<u8>)>,
    pub sequence: u64,
}

pub(super) struct Source {
    readers: Readers,
    pipes: Vec<Group>,
}

impl Source {
    pub fn open(pipe: bool) -> io::Result<Self> {
        let mut pipes = Vec::new();
        let readers = if pipe {
            // -B는 헤더까지 보존한다. 단일 logcat -b main -b system은 v1에서
            // 출처를 복구할 수 없으므로 각 링별로 별도 파이프를 연다.
            let mut ring = |name: &str| -> io::Result<File> {
                let mut proc = Group::spawn(
                    Command::new(crate::path("/system/bin/logcat"))
                        .args(["-B", "-b", name, "*:V"])
                        .stdin(Stdio::null())
                        .stdout(Stdio::piped())
                        .stderr(Stdio::null()),
                )?;
                let fd: OwnedFd = proc
                    .0
                    .stdout
                    .take()
                    .ok_or_else(|| io::Error::other("logcat stdout"))?
                    .into();
                pipes.push(proc);
                Ok(File::from(fd))
            };
            Readers::from_files(ring("main")?, ring("system")?)?
        } else {
            Readers::open()?
        };
        Ok(Self { readers, pipes })
    }

    pub fn start(mut self, zone: Zone) -> io::Result<Pump> {
        let (tx, rx) = mpsc::sync_channel(512);
        let stop = Arc::new(AtomicBool::new(false));
        let flag = stop.clone();
        let tid = Arc::new(Mutex::new(0));
        let worker_id = tid.clone();
        let thread = thread::Builder::new()
            .name("DLogdReader".into())
            .spawn(move || {
                let _registration = ReaderTid::register(worker_id, &flag);
                let mut sequence = [0u64; 2];
                let consume = |e: crate::sys::logger::Entry<'_>| {
                    let cursor = &mut sequence[usize::from(e.ring == RingId::System)];
                    *cursor = cursor.saturating_add(1);
                    // 부분 메시지를 독립 마커로 받아들이지 않는다.
                    if e.tag == b"DanpungLogEpoch" && e.message.contains(&b'\n') {
                        return;
                    }
                    let basic_tag = e.allowed(BASIC_TAGS);
                    let detail_tag = e.allowed(DETAIL_TAGS);
                    for message in e.message.split_inclusive(|&byte| byte == b'\n') {
                        let msg = message.strip_suffix(b"\n").unwrap_or(message);
                        let signal = crate::logd::high_signal(e.tag,msg);
                        let basic = basic_tag || signal && crate::logd::numeric_diagnostic(e.tag,msg).is_some();
                        let detail = detail_tag || signal;
                        if basic || detail {
                            let entry = crate::sys::logger::Entry { message, ..e };
                            let epoch = (entry.tag == b"DanpungLogEpoch").then(|| (entry.pid, msg.to_vec()));
                            let _ = tx.send(Ok(Frame {
                                ring: e.ring, basic, detail, line: entry.threadtime(&zone),
                                epoch, sequence: *cursor,
                            }));
                        }
                    }
                };
                let result = if self.pipes.is_empty() {
                    self.readers.run_until(&flag, consume, |_| {})
                } else {
                    self.readers.run_pipe_until(&flag, consume, |_| {})
                };
                let result = result.and_then(|()| {
                    for child in &mut self.pipes {
                        if child.status()?.is_some_and(|s| !s.success())
                            && !flag.load(Ordering::Acquire)
                        {
                            return Err(io::Error::other("logcat exited"));
                        }
                    }
                    Ok(())
                });
                if let Err(e) = result {
                    let _ = tx.send(Err(e));
                }
            })?;
        Ok(Pump {
            rx,
            stop,
            tid,
            thread: Some(thread),
        })
    }
}

pub(super) struct Pump {
    pub rx: Receiver<io::Result<Frame>>,
    stop: Arc<AtomicBool>,
    tid: Arc<Mutex<u32>>,
    thread: Option<JoinHandle<()>>,
}

impl Pump {
    // 정상 종료 시 소유자가 rx를 EOF까지 배출한 뒤 Drop한다.
    pub fn stop(&self) {
        // 등록과 해제를 동일 잠금으로 직렬화한다. send/poll에서 대기 중인
        // 리더도 즉시 승격되며 종료 뒤 재사용된 TID에는 접근하지 않는다.
        let tid = self.tid.lock().unwrap_or_else(|e| e.into_inner());
        if *tid != 0 && !self.stop.load(Ordering::Relaxed) {
            promote_tid(*tid);
        }
        self.stop.store(true, Ordering::Release);
    }
}

struct ReaderTid(Arc<Mutex<u32>>);
impl ReaderTid {
    fn register(slot: Arc<Mutex<u32>>, stop: &AtomicBool) -> Self {
        let tid = unsafe { gettid() } as u32;
        {
            let mut guard = slot.lock().unwrap_or_else(|e| e.into_inner());
            *guard = tid;
            if stop.load(Ordering::Acquire) {
                promote_tid(tid);
            }
        }
        Self(slot)
    }
}
impl Drop for ReaderTid {
    fn drop(&mut self) {
        *self.0.lock().unwrap_or_else(|e| e.into_inner()) = 0;
    }
}

impl Drop for Pump {
    fn drop(&mut self) {
        self.stop();
        // 실패 경로에서도 가득 찬 채널의 송신자를 먼저 깨운다.
        self.rx = mpsc::channel().1;
        if let Some(worker) = self.thread.take() {
            let _ = worker.join();
        }
    }
}

extern "C" {
    fn gettid() -> i32;
    fn setpriority(which: i32, who: u32, nice: i32) -> i32;
}

fn promote_tid(tid: u32) {
    if let Ok(mut tasks) = std::fs::OpenOptions::new()
        .append(true)
        .open(crate::path("/dev/cpuctl/apps/tasks"))
    {
        let _ = writeln!(tasks, "{tid}");
    }
    unsafe { setpriority(0, tid, 0) };
}
