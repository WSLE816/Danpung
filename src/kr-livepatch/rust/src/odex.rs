//! Legacy KitKat dexopt entry point. Modern system apps use NEMESIS engine=dex.
use std::fs;
use std::io::{self, Write};
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};
use std::process::Command;

// ZIP uses reflected IEEE CRC-32. Generate the byte table at compile time.
const CRC_TABLE: [u32; 256] = {
    let mut table = [0u32; 256];
    let mut i = 0;
    while i < table.len() {
        let mut v = i as u32;
        let mut bit = 0;
        while bit < 8 {
            v = (v >> 1) ^ (0xedb88320 & 0u32.wrapping_sub(v & 1));
            bit += 1;
        }
        table[i] = v;
        i += 1;
    }
    table
};

fn crc32(bytes: &[u8]) -> u32 {
    let mut crc = !0u32;
    for &b in bytes {
        crc = (crc >> 8) ^ CRC_TABLE[usize::from((crc as u8) ^ b)];
    }
    !crc
}

fn put16(header: &mut [u8], i: usize, val: u16) {
    header[i..i + 2].copy_from_slice(&val.to_le_bytes());
}
fn put32(header: &mut [u8], i: usize, val: u32) {
    header[i..i + 4].copy_from_slice(&val.to_le_bytes());
}

// Keep only the two fixed-size ZIP records in memory alongside the verified DEX.
fn write_dex_zip(file: &mut impl Write, dex: &[u8]) -> io::Result<()> {
    const NAME: &[u8] = b"classes.dex";
    let date = (46 << 9) | (10 << 5) | 18;
    let crc = crc32(dex);
    let mut local = [0; 30 + NAME.len()];
    local[30..].copy_from_slice(NAME);
    put32(&mut local, 0, 0x04034b50);
    put16(&mut local, 4, 10);
    put16(&mut local, 12, date);
    put32(&mut local, 14, crc);
    put32(&mut local, 18, dex.len() as u32);
    put32(&mut local, 22, dex.len() as u32);
    put16(&mut local, 26, NAME.len() as u16);
    let mut footer = [0; 46 + NAME.len() + 22];
    let (central, end) = footer.split_at_mut(46 + NAME.len());
    central[46..].copy_from_slice(NAME);
    put32(central, 0, 0x02014b50);
    put16(central, 4, 10);
    put16(central, 6, 10);
    put16(central, 14, date);
    put32(central, 16, crc);
    put32(central, 20, dex.len() as u32);
    put32(central, 24, dex.len() as u32);
    put16(central, 28, NAME.len() as u16);
    put32(central, 38, 0x81a40000);
    put32(end, 0, 0x06054b50);
    put16(end, 8, 1);
    put16(end, 10, 1);
    put32(end, 12, central.len() as u32);
    put32(end, 16, (local.len() + dex.len()) as u32);
    file.write_all(&local)?;
    file.write_all(dex)?;
    file.write_all(&footer)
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
    fs::File::create_new(&zip)
        .and_then(|mut file| write_dex_zip(&mut file, dex))
        .map_err(|e| e.to_string())?;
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stored_zip_matches_kitkat_fixture_and_propagates_short_writes() {
        assert_eq!(crc32(b""), 0);
        assert_eq!(crc32(b"123456789"), 0xcbf43926);
        let mut archive = Vec::new();
        write_dex_zip(&mut archive, b"123456789").unwrap();
        // Independent Python zipfile fixture, DOS date 2026-10-18, version 10.
        assert_eq!(crate::md5(&archive), "0fa8dbc5816fd1f14eac0bd09690dc3c");
        for limit in [0, 40, 41, 49, 50, 128] {
            let mut partial = vec![0; limit];
            let err = write_dex_zip(&mut partial.as_mut_slice(), b"123456789").unwrap_err();
            assert_eq!(err.kind(), io::ErrorKind::WriteZero);
            assert_eq!(partial, archive[..limit]);
        }
    }
}
