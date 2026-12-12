// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::time::Duration;

pub(super) struct SettingsLock {
    mine: String,
}
fn token(pid: &str) -> Option<String> {
    if pid.is_empty() || !pid.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let file = format!("/proc/{pid}/stat");
    let stat = fs::read_to_string(path(&file))
        .or_else(|_| fs::read_to_string(&file))
        .ok()?;
    if stat.split_once(' ')?.0 != pid {
        return None;
    }
    let mut fields = stat.rsplit_once(") ")?.1.split_ascii_whitespace();
    if matches!(fields.next()?, "Z" | "x" | "X") {
        return None;
    }
    let start = fields.nth(18)?;
    start
        .bytes()
        .all(|b| b.is_ascii_digit())
        .then(|| start.to_owned())
}
pub(super) fn live(record: &str) -> bool {
    let mut fields = record.split_ascii_whitespace();
    let (Some(pid), Some(start), Some(boot), None) =
        (fields.next(), fields.next(), fields.next(), fields.next())
    else {
        return false;
    };
    boot == super::super::boot() && token(pid).as_deref() == Some(start)
}
fn publish(dir: &Path, mine: &str) -> io::Result<()> {
    let temp = dir.join(format!("owner.tmp.{}", std::process::id()));
    let mut f = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&temp)?;
    f.write_all(format!("{mine}\n").as_bytes())?;
    fs::rename(temp, dir.join("owner"))
}
fn discard(dir: &Path) -> bool {
    let gone = dir.with_file_name(format!(
        "{}.gone.{}",
        dir.file_name().unwrap_or_default().to_string_lossy(),
        std::process::id()
    ));
    !exists(&gone) && fs::rename(dir, &gone).is_ok() && fs::remove_dir_all(gone).is_ok()
}
fn evict(lock: &Path, dead: &str, mine: &str, allow_blank: bool) -> bool {
    let ev = control("settings.lock.evict");
    if fs::DirBuilder::new().mode(0o700).create(&ev).is_err() {
        if fs::symlink_metadata(&ev).is_ok_and(|m| m.is_dir()) {
            let observed = first(&ev.join("owner"));
            if (allow_blank || !observed.is_empty())
                && !live(&observed)
                && observed == first(&ev.join("owner"))
            {
                discard(&ev);
            }
        }
        return false;
    }
    let removed = publish(&ev, mine).is_ok()
        && (allow_blank || !dead.is_empty())
        && first(&lock.join("owner")) == dead
        && !live(dead)
        && fs::symlink_metadata(lock).is_ok_and(|m| m.is_dir())
        && discard(lock);
    discard(&ev);
    removed
}
impl SettingsLock {
    pub(super) fn take(max: u8) -> Result<Self, &'static str> {
        ensure_dir(&control(""), 0o755).map_err(|_| NO_DIR)?;
        let lock = control("settings.lock");
        let pid = std::process::id().to_string();
        let start = token(&pid).ok_or(NO_DIR)?;
        let boot = super::super::boot();
        if boot.is_empty() {
            return Err(NO_DIR);
        }
        let mine = format!("{pid} {start} {boot}");
        let (mut tries, mut blank, mut evicted, mut miss) = (0, 0, 0, 0);
        loop {
            if fs::DirBuilder::new().mode(0o700).create(&lock).is_ok() {
                if publish(&lock, &mine).is_ok() {
                    return Ok(Self { mine });
                }
                let _ = fs::remove_dir_all(&lock);
                return Err(NO_DIR);
            }
            match fs::symlink_metadata(&lock) {
                Err(e) if e.kind() == io::ErrorKind::NotFound && miss < 2 => {
                    miss += 1;
                    continue;
                }
                Ok(m) if m.is_dir() => miss = 0,
                _ => return Err(NO_DIR),
            }
            let dead = first(&lock.join("owner"));
            blank = if dead.is_empty() { blank + 1 } else { 0 };
            if evicted < 3
                && (!dead.is_empty() || blank >= 3)
                && !live(&dead)
                && evict(&lock, &dead, &mine, blank >= 3)
            {
                evicted += 1;
                blank = 0;
                continue;
            }
            if tries >= max {
                return Err(BUSY);
            }
            tries += 1;
            std::thread::sleep(Duration::from_secs(1));
        }
    }
}
impl Drop for SettingsLock {
    fn drop(&mut self) {
        let lock = control("settings.lock");
        if first(&lock.join("owner")) == self.mine {
            discard(&lock);
        }
    }
}
