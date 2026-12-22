// SPDX-License-Identifier: GPL-3.0-or-later
//! Keep the same mount and directory descriptors from selection through readback.
//! Only the two fixed directory names are traversed. No path is supplied by the app.
use super::{bad, pick_usb, zip, File, Usb, NOFOLLOW};
use std::fs::{self, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::{ffi::OsStrExt, fs::MetadataExt, fs::OpenOptionsExt, io::AsRawFd};
use std::path::{Path, PathBuf};

const MAX_FILES: usize = 24;
const MAX_BYTES: u64 = 8192;

fn hex(bytes: &[u8]) -> String {
    use std::fmt::Write;
    let mut text = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        let _ = write!(text, "{b:02x}");
    }
    text
}

fn fd_path(file: &File) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", file.as_raw_fd()))
}

fn directory(parent: &Path, name: &str, create: bool) -> io::Result<Option<File>> {
    let p = parent.join(name);
    let flags = NOFOLLOW
        | if cfg!(target_arch = "arm") {
            0x4000
        } else {
            0x10000
        };
    let open = || OpenOptions::new().read(true).custom_flags(flags).open(&p);
    match open() {
        Ok(dir) => Ok(Some(dir)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            if !create {
                return Ok(None);
            }
            fs::create_dir(&p)?;
            open().map(Some)
        }
        Err(e) => Err(e),
    }
}

pub(in crate::ctl) struct Entry {
    pub label: String,
    pub digest: String,
    pub text: Option<String>,
}

pub(in crate::ctl) struct Medium {
    usb: Usb,
    pub identity: String,
}

impl Medium {
    pub fn open() -> io::Result<Self> {
        let usb = Usb::new(pick_usb(None)?)?;
        let (mount, dev) = zip::mount_identity(&usb.name).ok_or_else(bad)?;
        let meta = fs::metadata(usb.root())?;
        let binding = format!("{}:{mount}:{dev}:{}:{}", usb.name, meta.dev(), meta.ino());
        let identity = hex(&d_common::sha256(binding.as_bytes()));
        usb.check()?;
        Ok(Self { usb, identity })
    }

    fn folder(&self, create: bool) -> io::Result<Option<File>> {
        self.subfolder("FILTERS", create)
    }

    fn subfolder(&self, child: &str, create: bool) -> io::Result<Option<File>> {
        self.usb.check()?;
        let root = self.usb.root();
        let Some(parent) = directory(&root, "DANPUNG", create)? else {
            return Ok(None);
        };
        let leaf = directory(&fd_path(&parent), child, create)?;
        let root_dev = fs::metadata(&root)?.dev();
        if parent.metadata()?.dev() != root_dev
            || leaf
                .as_ref()
                .is_some_and(|dir| dir.metadata().map_or(true, |m| m.dev() != root_dev))
        {
            return Err(bad());
        }
        self.usb.check()?;
        Ok(leaf)
    }

    fn check(&self, held: &File) -> io::Result<()> {
        self.check_folder("FILTERS", held)
    }

    fn check_folder(&self, child: &str, held: &File) -> io::Result<()> {
        let current = self.subfolder(child, false)?.ok_or_else(bad)?;
        if !zip::same_inode(&held.metadata()?, &current.metadata()?)
            || pick_usb(None)? != self.usb.name
        {
            return Err(bad());
        }
        Ok(())
    }

    pub fn entries(&self) -> io::Result<Vec<Entry>> {
        let Some(dir) = self.folder(false)? else {
            return Ok(Vec::new());
        };
        let mut files = Vec::new();
        for entry in fs::read_dir(fd_path(&dir))? {
            let item = entry?;
            let name = item.file_name();
            if name.as_bytes().starts_with(b".") || !name.as_bytes().ends_with(b".toml") {
                continue;
            }
            if files.len() >= MAX_FILES {
                return Err(bad());
            }
            files.push(name);
        }
        files.sort_unstable();
        let mut out = Vec::new();
        for file in files {
            let path = fd_path(&dir).join(&file);
            let raw = self.read(&path);
            let (digest, text) = match raw {
                Ok((bytes, metadata)) => {
                    let mut bound =
                        format!("{}:{}:{}:", self.identity, metadata.dev(), metadata.ino())
                            .into_bytes();
                    bound.extend_from_slice(file.as_bytes());
                    bound.push(0);
                    bound.extend_from_slice(&bytes);
                    (
                        hex(&d_common::sha256(&bound)),
                        String::from_utf8(bytes).ok(),
                    )
                }
                Err(_) => (String::new(), None),
            };
            let label = file
                .to_str()
                .filter(|s| s.len() <= 80 && !s.chars().any(char::is_control))
                .map_or_else(|| "-".into(), |s| hex(s.as_bytes()));
            out.push(Entry {
                label,
                digest,
                text,
            });
        }
        self.check(&dir)?;
        Ok(out)
    }

    fn read(&self, p: &Path) -> io::Result<(Vec<u8>, fs::Metadata)> {
        self.read_limited(p, MAX_BYTES)
    }

    fn read_limited(&self, p: &Path, max_bytes: u64) -> io::Result<(Vec<u8>, fs::Metadata)> {
        let named = fs::symlink_metadata(p)?;
        if !named.is_file() || named.len() > max_bytes || named.nlink() != 1 {
            return Err(bad());
        }
        let file = OpenOptions::new()
            .read(true)
            .custom_flags(NOFOLLOW | 0x800)
            .open(p)?;
        let before = file.metadata()?;
        if !zip::same_inode(&named, &before)
            || !before.is_file()
            || before.dev() != fs::metadata(self.usb.root())?.dev()
        {
            return Err(bad());
        }
        let mut bytes = Vec::new();
        (&file).take(max_bytes + 1).read_to_end(&mut bytes)?;
        let after = fs::symlink_metadata(p)?;
        if bytes.len() as u64 > max_bytes
            || !zip::same_inode(&before, &after)
            || before.len() != bytes.len() as u64
            || super::stamp_for(&before) != super::stamp_for(&after)
        {
            return Err(bad());
        }
        Ok((bytes, after))
    }

    pub fn export(&self, id: u8, data: &str) -> io::Result<String> {
        if data.len() as u64 > MAX_BYTES || self.entries()?.len() >= MAX_FILES {
            return Err(bad());
        }
        self.write_new("FILTERS", data, MAX_BYTES, |n| {
            format!("route-{id:02}-{n:02}.toml")
        })
    }

    // Numbered slots only. Never accept an arbitrary filename from the manager or a USB file.
    pub fn backups(&self) -> io::Result<Vec<u8>> {
        let Some(dir) = self.subfolder("BACKUP", false)? else {
            return Ok(Vec::new());
        };
        let mut ids = Vec::new();
        for id in 1..=99 {
            let path = fd_path(&dir).join(format!("settings-{id:02}.dpb"));
            match fs::symlink_metadata(path) {
                Ok(m) if m.is_file() && m.nlink() == 1 => ids.push(id),
                Ok(_) => (),
                Err(e) if e.kind() == io::ErrorKind::NotFound => (),
                Err(e) => return Err(e),
            }
        }
        self.check_folder("BACKUP", &dir)?;
        Ok(ids)
    }

    pub fn backup(&self, id: u8, limit: usize) -> io::Result<String> {
        if !(1..=99).contains(&id) {
            return Err(bad());
        }
        let dir = self.subfolder("BACKUP", false)?.ok_or_else(bad)?;
        let file = fd_path(&dir).join(format!("settings-{id:02}.dpb"));
        let (bytes, _) = self.read_limited(&file, limit as u64)?;
        self.check_folder("BACKUP", &dir)?;
        String::from_utf8(bytes).map_err(|_| bad())
    }

    pub fn save_backup(&self, data: &str, limit: usize) -> io::Result<String> {
        self.write_new("BACKUP", data, limit as u64, |n| {
            format!("settings-{n:02}.dpb")
        })
    }

    fn write_new(
        &self,
        child: &str,
        data: &str,
        limit: u64,
        name_for: impl Fn(u8) -> String,
    ) -> io::Result<String> {
        if data.len() as u64 > limit {
            return Err(bad());
        }
        let dir = self.subfolder(child, true)?.ok_or_else(bad)?;
        self.check_folder(child, &dir)?;
        for suffix in 1..=99 {
            let name = name_for(suffix);
            let path = fd_path(&dir).join(&name);
            let mut file = match OpenOptions::new()
                .write(true)
                .create_new(true)
                .custom_flags(NOFOLLOW)
                .open(&path)
            {
                Ok(f) => f,
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(e) => return Err(e),
            };
            let result = (|| {
                file.write_all(data.as_bytes())?;
                file.sync_all()?;
                zip::parent_barrier(&dir)?;
                let (bytes, named) = self.read_limited(&path, limit)?;
                if bytes != data.as_bytes() || !zip::same_inode(&named, &file.metadata()?) {
                    return Err(bad());
                }
                self.check_folder(child, &dir)
            })();
            if result.is_err() {
                if let (Ok(named), Ok(held)) = (fs::symlink_metadata(&path), file.metadata()) {
                    if zip::same_inode(&named, &held) {
                        let _ = fs::remove_file(&path);
                    }
                }
            }
            result?;
            return Ok(name);
        }
        Err(bad())
    }
}
