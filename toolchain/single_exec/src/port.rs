// SPDX-License-Identifier: GPL-3.0-or-later
//! One synchronous stock-only request. Never change the engine or retry a failure.
use super::{catalog::Catalog, read, Result, MAX};
use std::fs;
use std::io::Write;
use std::os::unix::fs::DirBuilderExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

#[cfg(any(not(feature = "replay"), target_arch = "arm"))]
const JAR: &str = "/data/nemesis/livepatch/engine/porter.jar";
#[cfg(any(not(feature = "replay"), target_arch = "arm"))]
const PIN: &str = "a078c9f81681f06ea96a9ebb5760ea7fb6216eec91ccaa36a313312be6177e15";
#[cfg(any(not(feature = "replay"), target_arch = "arm"))]
fn vm() -> Result<Command> {
    if super::digest(&read(Path::new(JAR))?) != PIN {
        return Err("unsupported porter.jar".into());
    }
    let mut cmd = Command::new("/system/bin/dalvikvm");
    cmd.args([
        "-Xms512m",
        "-Xmx512m",
        "-XX:HeapMinFree=16m",
        "-XX:HeapMaxFree=128m",
        "-cp",
        JAR,
    ]);
    Ok(cmd)
}
#[cfg(all(feature = "replay", not(target_arch = "arm")))]
fn vm() -> Result<Command> {
    let mut cmd = Command::new("java");
    cmd.args(["-Xmx2048m", "-cp", &std::env::var("DANPUNG_REPLAY_CP")?]);
    Ok(cmd)
}

struct Scratch(PathBuf);
impl Drop for Scratch {
    fn drop(&mut self) {
        for file in ["job.dz", "job.dz.tmp", "report.json"] {
            let _ = fs::remove_file(self.0.join(file));
        }
        let _ = fs::remove_dir(&self.0);
    }
}
fn crc32(data: &[u8]) -> u32 {
    let mut crc = !0u32;
    for b in data {
        crc ^= *b as u32;
        for _ in 0..8 {
            crc = (crc >> 1) ^ (0xedb88320 & 0u32.wrapping_sub(crc & 1))
        }
    }
    !crc
}
fn word(data: &[u8], at: usize) -> Result<usize> {
    let bytes = data.get(at..).and_then(<[_]>::first_chunk).ok_or("truncated DEX field")?;
    Ok(u32::from_le_bytes(*bytes) as usize)
}
pub fn check_dex(data: &[u8]) -> Result<()> {
    if data.len() < 112
        || !data.starts_with(b"dex\n035\0")
        || word(data, 32)? != data.len()
        || word(data, 36)? != 112
        || word(data, 40)? != 0x12345678
    {
        return Err("invalid DEX header".into());
    }
    let (mut a, mut b) = (1u32, 0u32);
    for x in &data[12..] {
        a = (a + *x as u32) % 65521;
        b = (b + a) % 65521
    }
    if word(data, 8)? != ((b << 16) | a) as usize {
        return Err("DEX checksum".into());
    }
    Ok(())
}
fn unpack(bytes: &[u8]) -> Result<Vec<u8>> {
    if bytes.len() < 16
        || !bytes.starts_with(b"NDZ1")
        || word(bytes, 12)? != bytes.len() - 16
        || !(112..=MAX).contains(&word(bytes, 8)?)
    {
        return Err("invalid porter output length".into());
    }
    let dex = miniz_oxide::inflate::decompress_to_vec_with_limit(&bytes[16..], word(bytes, 8)?)
        .map_err(|_| "bad compressed DEX")?;
    if dex.len() != word(bytes, 8)? || crc32(&dex) as usize != word(bytes, 4)? {
        return Err("NDZ1 checksum".into());
    }
    check_dex(&dex)?;
    Ok(dex)
}
fn success(stdout: &[u8]) -> Result<()> {
    let reply = std::str::from_utf8(stdout)?
        .lines()
        .filter(|line| line.starts_with("R "))
        .collect::<Vec<_>>();
    if !matches!(
        reply.as_slice(),
        ["R ok identical" | "R ok names hit" | "R ok learned"]
    ) {
        return Err("porter rejected target or missing reply".into());
    }
    Ok(())
}
pub fn rebuild(
    catalog: &Catalog<'_>,
    system: &Path,
    gen: &str,
    app: &str,
    source: &[u8],
) -> Result<Vec<u8>> {
    let pack = format!("pack/{gen}");
    for name in crate::catalog::APPS {
        for (dir, ext) in [
            ("delta", "delta"),
            ("fp", "ids"),
            ("fp", "zip"),
            ("ref", "res"),
        ] {
            catalog.member(&format!("{pack}/{dir}/{name}.{ext}"))?;
        }
    }
    let base = if cfg!(all(feature = "replay", not(target_arch = "arm"))) {
        std::env::temp_dir()
    } else {
        PathBuf::from("/data/local/tmp")
    };
    let root = base.join(format!("danpung-port-{}", std::process::id()));
    let dir = root.to_str().ok_or("invalid temporary directory")?;
    let sys = system.to_str().ok_or("invalid system directory")?;
    if [sys, dir].iter().any(|s| s.contains(['\t', '\n', '\r'])) {
        return Err("invalid paths".into());
    }
    fs::DirBuilder::new().mode(0o700).create(&root)?;
    let _scratch = Scratch(root.clone());
    let original = format!("{sys}/app/{app}.odex");
    let q=format!("port\t{app}\t{pack}\t{original}\t{original}\t{sys}/app/{app}.apk\t{dir}/job.dz\t1\t-\t-\t0.00\t100.00\t{dir}/report.json\n");
    let mut child = vm()?
        .args([
            "porter.Main",
            "serve",
            &format!("{sys}/framework"),
            &format!("{sys}/app"),
        ])
        .env_remove("PORTER_CACHE")
        .env_remove("PORTER_DEODEX")
        .env_remove("PORTER_UI")
        .env_remove("PORTER_CACHE_KEY")
        .env("PORTER_UI_STATUS", "0")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()?;
    let sent = child
        .stdin
        .take()
        .ok_or("missing pipe")?
        .write_all(q.as_bytes());
    let result = child.wait_with_output()?;
    sent?;
    if !result.status.success() {
        return Err("porter process failed".into());
    }
    success(&result.stdout)?;
    read(&root.join("report.json"))?;
    if read(Path::new(&original))? != source {
        return Err("stock changed during port".into());
    }
    unpack(&read(&root.join("job.dz"))?)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn protocol_is_one_success() {
        assert!(success(b"H names hit\nN x\nR ok learned\n").is_ok());
        for bad in [
            "",
            "R ok",
            "R fail conflicts",
            "R ok identical\nR fail other",
            "R ok identical\nR ok learned",
        ] {
            assert!(success(bad.as_bytes()).is_err())
        }
    }
    #[test]
    fn reject_invalid_payloads() {
        assert_eq!(crc32(b"123456789"), 0xcbf43926);
        for size in 0..116 {
            assert!(unpack(&vec![0; size]).is_err());
            assert!(check_dex(&vec![0; size]).is_err())
        }
        assert!(unpack(b"NDZ1\0\0\0\0\xff\xff\xff\xff\0\0\0\0").is_err());
    }
}
