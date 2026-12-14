//! Legacy KitKat dexopt entry point. Modern system apps use NEMESIS engine=dex.
use std::fs;
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};
use std::process::Command;

fn crc32(bytes: &[u8]) -> u32 {
    let mut crc = !0u32;
    for &b in bytes {
        crc ^= u32::from(b);
        for _ in 0..8 {
            crc = (crc >> 1) ^ (0xedb88320 & 0u32.wrapping_sub(crc & 1));
        }
    }
    !crc
}

fn put16(header: &mut [u8], i: usize, val: u16) {
    header[i..i + 2].copy_from_slice(&val.to_le_bytes());
}
fn put32(header: &mut [u8], i: usize, val: u32) {
    header[i..i + 4].copy_from_slice(&val.to_le_bytes());
}

fn dex_zip(dex: &[u8]) -> Vec<u8> {
    let name = b"classes.dex";
    let date = (46 << 9) | (10 << 5) | 18;
    let crc = crc32(dex);
    let mut local = [0; 30];
    put32(&mut local, 0, 0x04034b50);
    put16(&mut local, 4, 10);
    put16(&mut local, 12, date);
    put32(&mut local, 14, crc);
    put32(&mut local, 18, dex.len() as u32);
    put32(&mut local, 22, dex.len() as u32);
    put16(&mut local, 26, name.len() as u16);
    let mut central = [0; 46];
    put32(&mut central, 0, 0x02014b50);
    put16(&mut central, 4, 10);
    put16(&mut central, 6, 10);
    put16(&mut central, 14, date);
    put32(&mut central, 16, crc);
    put32(&mut central, 20, dex.len() as u32);
    put32(&mut central, 24, dex.len() as u32);
    put16(&mut central, 28, name.len() as u16);
    put32(&mut central, 38, 0x81a40000);
    let mut end = [0; 22];
    put32(&mut end, 0, 0x06054b50);
    put16(&mut end, 8, 1);
    put16(&mut end, 10, 1);
    put32(&mut end, 12, (central.len() + name.len()) as u32);
    put32(&mut end, 16, (local.len() + name.len() + dex.len()) as u32);
    [local.as_slice(), name, dex, &central, name, &end].concat()
}

struct Scratch(PathBuf);

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_file(self.0.join("app.zip"));
        let _ = fs::remove_file(self.0.join("app.odex"));
        let _ = fs::remove_dir(&self.0);
    }
}

pub fn install(dex: &[u8], output: &Path) -> Result<u128, String> {
    let path = Path::new("/data/local/tmp").join(format!("lp-danpung.{}", std::process::id()));
    fs::DirBuilder::new()
        .mode(0o700)
        .create(&path)
        .map_err(|e| e.to_string())?;
    let scratch = Scratch(path);
    let zip = scratch.0.join("app.zip");
    let optimized = scratch.0.join("app.odex");
    fs::write(&zip, dex_zip(dex)).map_err(|e| e.to_string())?;
    let boot = [
        "core",
        "conscrypt",
        "okhttp",
        "core-junit",
        "bouncycastle",
        "ext",
        "framework",
        "framework2",
        "telephony-common",
        "voip-common",
        "mms-common",
        "android.policy",
        "services",
        "apache-xml",
        "webviewchromium",
        "automotive",
    ]
    .map(|s| format!("/system/framework/{s}.jar"))
    .join(":");
    let mut command = Command::new("/system/bin/dexopt");
    command
        .arg("--preopt")
        .arg(&zip)
        .arg(&optimized)
        .arg("v=a o=v m=y u=n")
        .env(
            "PATH",
            "/data/nemesis/bin:/sbin:/system/sbin:/system/bin:/system/xbin",
        )
        .env("ANDROID_ROOT", "/system")
        .env("ANDROID_DATA", "/data")
        .env("BOOTCLASSPATH", boot);
    let started = std::time::Instant::now();
    let status = command.status().map_err(|e| e.to_string())?;
    let dexopt_ms = started.elapsed().as_millis();
    if !status.success() {
        return Err("dexopt --preopt failed".into());
    }
    let data =
        super::read_regular(&optimized, super::delta::MAX_OUT, false).map_err(|e| e.to_string())?;
    if !data.starts_with(b"dey\n") {
        return Err("dexopt produced invalid output".into());
    }
    super::publish(output, &data)?;
    Ok(dexopt_ms)
}
