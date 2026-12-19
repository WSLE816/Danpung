// SPDX-License-Identifier: GPL-3.0-or-later
mod area;
use crate::path;
use std::{
    env, fs,
    io::{self, Read, Write},
    os::unix::net::UnixStream,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::OnceLock,
    time::{Duration, Instant},
};

fn invalid() -> io::Error {
    io::ErrorKind::InvalidInput.into()
}
fn check(name: &str) -> io::Result<()> {
    if name.is_empty()
        || name.len() > 31
        || name.starts_with('.')
        || name.ends_with('.')
        || name.contains("..")
        || !name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
    {
        return Err(invalid());
    }
    Ok(())
}
fn mock_dir() -> Option<PathBuf> {
    env::var_os("DANPUNG_PROP_MOCK_DIR").map(PathBuf::from)
}
fn tool(cmd: &str) -> Command {
    let system = path(&format!("/system/bin/{cmd}"));
    Command::new(if system.is_file() { system } else { cmd.into() })
}
// The always-on reader must never fork a getprop subprocess for a sample.
pub(crate) fn mapped(name: &str) -> io::Result<Option<String>> {
    check(name)?;
    if let Some(dir) = mock_dir() {
        return match fs::read_to_string(dir.join(name)) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(String::new()),
            result => result,
        }
        .map(Some);
    }
    static AREA: OnceLock<area::Area> = OnceLock::new();
    if AREA.get().is_none() {
        match fs::File::open(path("/dev/__properties__")) {
            Ok(file) => {
                let _ = AREA.set(area::Area::open(&file)?);
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
    }
    if let Some(area) = AREA.get() {
        return area.get(name).map(Some);
    }
    Ok(None)
}
pub(crate) fn get(name: &str) -> io::Result<String> {
    if let Some(value) = mapped(name)? {
        return Ok(value);
    }
    let output = tool("getprop").arg(name).output()?;
    if !output.status.success() {
        return Err(io::Error::other("getprop"));
    }
    let s = String::from_utf8(output.stdout).map_err(|_| invalid())?;
    Ok(s.trim_end_matches('\n').to_owned())
}

fn regular_or_absent(file: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(file) {
        Ok(meta) if meta.is_file() => Ok(true),
        Ok(_) => Err(invalid()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}
fn disk_file(name: &str) -> io::Result<PathBuf> {
    let dir = if let Some(dir) = env::var_os("LL_PROP_DIR") {
        PathBuf::from(dir)
    } else if let (Some(mock), None) = (mock_dir(), env::var_os("DANPUNG_ROOT")) {
        // 모의 영역만 지정한 호스트 실행에서도 실제 /data/property를 건드리지 않는다.
        let dir = mock.join(".persist");
        match fs::create_dir(&dir) {
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
            other => other?,
        }
        dir
    } else {
        path("/data/property")
    };
    if !dir.ancestors().any(Path::is_symlink) && fs::symlink_metadata(&dir)?.file_type().is_dir() {
        Ok(dir.join(name))
    } else {
        Err(invalid())
    }
}
pub(crate) fn write(name: &str, value: &str) -> io::Result<()> {
    check(name)?;
    if value.len() >= 128 || value.contains('\0') {
        return Err(invalid());
    }
    // 속성 서비스가 /data/property에 쓴 뒤에는 원상 복구할 수 없는 외부 쓰기가 발생한다.
    // 소켓과 도구 경로도 모의 속성과 동일한 파일 검사를 먼저 통과한다.
    let persistent = if name.starts_with("persist.") {
        let file = disk_file(name)?;
        regular_or_absent(&file)?;
        Some(file)
    } else {
        None
    };
    if let Some(dir) = mock_dir() {
        let live = dir.join(name);
        regular_or_absent(&live)?;
        if let Some(file) = persistent {
            fs::write(file, value)?;
        }
        // Android readers see a complete serial-checked grant. The file-backed
        // test area must not transiently turn that grant into an empty string.
        if name == d_common::hub::KEY {
            return crate::sys::atomic(&live, value.as_bytes());
        }
        return fs::write(live, value);
    }
    let mut msg = [0u8; 164];
    msg[0..4].copy_from_slice(&1u32.to_le_bytes());
    msg[4..4 + name.len()].copy_from_slice(name.as_bytes());
    msg[36..36 + value.len()].copy_from_slice(value.as_bytes());
    match UnixStream::connect(path("/dev/socket/property_service")) {
        Ok(mut socket) => {
            let timeout = Some(Duration::from_millis(250));
            socket.set_write_timeout(timeout)?;
            socket.set_read_timeout(timeout)?;
            // KitKat init의 recv 한 번에 고정 길이 전체가 도착해야 한다.
            if socket.write(&msg)? != msg.len() {
                return Err(io::ErrorKind::WriteZero.into());
            }
            if socket.read(&mut [0u8])? != 0 {
                return Err(invalid());
            }
            Ok(())
        }
        Err(e)
            if matches!(
                e.kind(),
                io::ErrorKind::NotFound | io::ErrorKind::ConnectionRefused
            ) =>
        {
            if tool("setprop")
                .args([name, value])
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status()?
                .success()
            {
                Ok(())
            } else {
                Err(io::Error::other("setprop"))
            }
        }
        Err(e) => Err(e),
    }
}
pub(crate) fn set(name: &str, value: &str) -> io::Result<()> {
    write(name, value)?;
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        match get(name) {
            Ok(current) if current == value => return Ok(()),
            Err(e)
                if !matches!(
                    e.kind(),
                    io::ErrorKind::Interrupted
                        | io::ErrorKind::TimedOut
                        | io::ErrorKind::WouldBlock
                        | io::ErrorKind::Other
                ) =>
            {
                return Err(e)
            }
            _ => {}
        }
        if Instant::now() >= deadline {
            return Err(io::ErrorKind::TimedOut.into());
        }
        std::thread::sleep(Duration::from_millis(5));
    }
}

pub(crate) const THEME_RETRY: &str = "sys.danpung.cpretry";

pub(crate) fn post_theme_retry(issued: i64) -> io::Result<()> {
    // 이전 done을 먼저 지우고 확인한다. 새 요청은 DiPO가 쓰기 완료 직후에도 소비할 수 있다.
    set(THEME_RETRY, "")?;
    write(THEME_RETRY, &format!("q{issued}"))
}

pub(crate) fn clear_persist(name: &str) -> io::Result<()> {
    if !name.starts_with("persist.") {
        return Err(invalid());
    }
    let legacy = matches!(
        name,
        "persist.danpung.switch.autoenter" | "persist.danpung.cp.skip_usb_reset"
    );
    if !legacy {
        check(name)?;
    }
    let file = disk_file(name)?;
    let present = regular_or_absent(&file)?;
    if !legacy {
        if !present && get(name)?.is_empty() {
            return Ok(());
        }
        set(name, "")?;
        std::thread::sleep(Duration::from_millis(5));
        if !get(name)?.is_empty() {
            return Err(io::Error::other("persist readback"));
        }
    }
    if regular_or_absent(&file)? {
        fs::remove_file(file)?;
    }
    Ok(())
}
pub(crate) fn run(args: &[String]) -> i32 {
    let result = match args {
        [op, name] if op == "get" => get(name).map(|s| replyln!("{s}")),
        [op, name, value] if op == "set" => set(name, value),
        [op, name] if op == "clear-persist" => clear_persist(name),
        _ => return 64,
    };
    if result.is_ok() {
        0
    } else {
        1
    }
}
