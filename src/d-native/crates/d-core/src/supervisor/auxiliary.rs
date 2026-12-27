// SPDX-License-Identifier: GPL-3.0-or-later
use super::{atomic, read, storage, Runtime};
use std::{
    fs::{self, OpenOptions},
    io::{self, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
};

pub(super) fn space(rt: &Runtime, active: &Path) -> io::Result<bool> {
    let mut free = storage::free_mib();
    if (0..64).contains(&free) {
        crate::logd::revoke_detail_cache(&rt.root);
        free = storage::free_mib();
    }
    if (0..64).contains(&free) {
        storage::mark(rt, "low_space", &format!("free_mib={free}"))?;
        return Ok(false);
    }
    if !rt.collecting() {
        storage::prune(rt, active)?;
    }
    Ok(true)
}

pub(super) struct Segment {
    pub dir: PathBuf,
    pub name: String,
    pub floor: String,
    previous_procs: String,
    proc_count: usize,
}

impl Segment {
    pub fn create(rt: &Runtime) -> io::Result<Self> {
        let seq = rt.root.join("seq");
        let mut n = read(&seq).trim().parse::<u32>().unwrap_or(0);
        let (dir, name) = loop {
            n = n
                .checked_add(1)
                .filter(|&n| n <= 999999)
                .ok_or_else(|| io::Error::other("seq"))?;
            let name = format!("s{n:06}");
            let dir = rt.root.join("seg").join(&name);
            match fs::create_dir(&dir) {
                Ok(()) => break (dir, name),
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(e) => return Err(e),
            }
        };
        atomic(&seq, format!("{n}\n").as_bytes())?;
        let floor = rt.now();
        Ok(Self {
            dir,
            name,
            floor,
            previous_procs: String::new(),
            proc_count: 0,
        })
    }

    pub fn metadata(&self, rt: &Runtime, new_reader: bool) -> io::Result<()> {
        let gap = new_reader && storage::ring_gap(rt)?;
        if gap {
            storage::mark(rt, "ring_gap", &format!("seg={}", self.name))?;
        }
        let version = crate::ctl::aa_version();
        let mode = if super::property("persist.danpung.lane.log") == "1" {
            "on"
        } else {
            "off"
        };
        let meta = format!("start_wall={}\naa_version={version}\nstart_uptime={}\nboot_id={}\nmode={mode}\nsession={}\nskip_before={}\nring_gap={}\n{}",
            rt.now(),crate::ctl::up_raw(),rt.boot,u8::from(super::regular(&rt.root.join("session"))),self.floor,u8::from(gap),
            crate::hooks::release_receipt());
        atomic(&self.dir.join("seg.meta"), meta.as_bytes())
    }

    pub fn beat(&mut self, _rt: &Runtime) -> io::Result<()> {
        let uptime = crate::ctl::up_raw();
        atomic(&self.dir.join("hb"), uptime.as_bytes())?;
        if self.proc_count < 512 {
            let procs = super::sample::processes().summary();
            if procs != self.previous_procs {
                let mut out = OpenOptions::new()
                    .append(true)
                    .create(true)
                    .mode(0o600)
                    .custom_flags(crate::ctl::NOFOLLOW)
                    .open(self.dir.join("procs.txt"))?;
                writeln!(out, "up={} {}", uptime.trim_end(), procs.trim_end())?;
                self.previous_procs = procs;
                self.proc_count += 1;
            }
        }
        Ok(())
    }

    pub fn close(&self, rt: &Runtime) -> io::Result<()> {
        // 모든 필터·표본기가 닫힌 뒤 한 번만 실제 바이트를 계수한다.
        storage::record(rt, &self.dir)?;
        storage::close_size(&self.dir)
    }
}
