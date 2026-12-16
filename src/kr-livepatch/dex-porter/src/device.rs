// SPDX-License-Identifier: GPL-3.0-or-later
//! LivePatch exec contract. The only child processes are the stock property
//! reader and KitKat dexopt. All DEX work happens in this process.
use crate::{binary, model::Result, transform};
use std::path::Path;

const APPS: [&str; 7] = [
    "HKMC_GPM",
    "HKMC_DiPO",
    "HKMC_Navi_ExSL",
    "Iap2ServerApp",
    "PhoneProjection",
    "Bluetooth",
    "HKMC_BtSettings",
];
const INDEX: &str = "files/dex-native/SHA256SUMS";
const MANIFEST: &str = "files/lp/manifest-dex.txt";

// LivePatch's exec cache includes the tool bytes. A change to an external
// plan must change the ELF even if every Rust source file stays the same.
fn check_stamp(index: &str, stamp: &str) -> Result<()> {
    let (tool, rows) = index.split_once('\n').ok_or("empty native index")?;
    if !tool.ends_with("  bin/lp-dex-porter") || rows.lines().count() != 14 {
        return Err("incomplete rule set".into());
    }
    let expected = format!(
        "DANPUNG-DNP1|{}|{}",
        env!("CARGO_PKG_VERSION"),
        binary::sha(rows.as_bytes())
    );
    if stamp != expected {
        return Err("native tool/rules mismatch".into());
    }
    Ok(())
}

fn read_text(path: &str) -> Result<String> {
    let data = binary::read(Path::new(path))?;
    if data.len() > 16384 {
        return Err("oversized manifest".into());
    }
    String::from_utf8(data).map_err(|_| "invalid manifest text".into())
}

fn plan(app: &str, generation: &str) -> Result<Vec<u8>> {
    if !APPS.contains(&app) || !matches!(generation, "V039" | "V040") {
        return Err("unknown native target".into());
    }
    let manifest = read_text(MANIFEST)?;
    let index = read_text(INDEX)?;
    let stamp = option_env!("DANPUNG_DEX_STAMP").ok_or("unbound native executable")?;
    check_stamp(&index, std::hint::black_box(stamp))?;
    if manifest.lines().any(|l| l.starts_with("odex|"))
        || !manifest
            .lines()
            .filter_map(|l| l.strip_prefix("porter-pack="))
            .eq([binary::sha(index.as_bytes())])
    {
        return Err("native index mismatch".into());
    }
    let name = format!("files/dex-native/{generation}/{app}.dnp");
    let mut sums = std::collections::BTreeMap::new();
    for row in index.lines() {
        let (sum, file) = row.split_once("  ").ok_or("bad digest row")?;
        if sums.insert(file, sum).is_some() {
            return Err("duplicate digest row".into());
        }
    }
    if sums.len() != 15 || !sums.contains_key("bin/lp-dex-porter") {
        return Err("incomplete native index".into());
    }
    let bytes = binary::read(Path::new(&name))?;
    if sums.get(name.as_str()).copied() != Some(binary::sha(&bytes).as_str()) {
        return Err("native recipe mismatch".into());
    }
    Ok(bytes)
}

// Verification uses the exact ELF and inputs shipped on USB. This mode
// does not run dexopt, write an app file, or accept arbitrary edit programs.
pub fn verify(app: &str, generation: &str, stock: &str, fw: &str) -> Result<()> {
    let rules = plan(app, generation)?;
    let dex = transform(&rules, Path::new(stock), Path::new(fw))?;
    // The host compares the full byte stream and retains this ARM output for
    // regression tests. No path supplied by a caller is opened for writing.
    std::io::Write::write_all(&mut std::io::stdout().lock(), &dex).map_err(|e| e.to_string())
}

#[cfg(unix)]
#[path = "../../rust/src/odex.rs"]
mod odex;

// odex.rs shares the 12 MiB output limit with lp-danpung. It does not
// need that executor's delta reader or any of its input formats.
#[cfg(unix)]
mod delta {
    pub const MAX_OUT: usize = 12 << 20;
}

#[cfg(unix)]
fn read_regular(path: &Path, max: usize, _follow: bool) -> std::io::Result<Vec<u8>> {
    let data = binary::read(path).map_err(std::io::Error::other)?;
    if data.len() > max {
        return Err(std::io::Error::other("oversized optimized output"));
    }
    Ok(data)
}

#[cfg(unix)]
fn publish(path: &Path, data: &[u8]) -> Result<()> {
    use std::{fs, io::Write, os::unix::fs::OpenOptionsExt};
    // No partial output if dexopt, ODEX validation or read-back fails.
    binary::odex(data)?;
    let dir = path.parent().ok_or("no output parent")?;
    let tmp = dir.join(format!(".lp-dex-porter.{}", std::process::id()));
    let mut file = fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .open(&tmp)
        .map_err(|e| e.to_string())?;
    let result = (|| -> std::io::Result<()> {
        file.write_all(data)?;
        file.sync_all()?;
        drop(file);
        if read_regular(&tmp, delta::MAX_OUT, false)? != data {
            return Err(std::io::Error::other("read-back mismatch"));
        }
        fs::rename(&tmp, path)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    result.map_err(|e| e.to_string())
}

#[cfg(any(test, unix))]
fn generation(product: &str) -> Result<&str> {
    let fields = product.split('.').collect::<Vec<_>>();
    match fields.as_slice() {
        [name, "KOR", kind, gen @ ("V039" | "V040"), revision, date]
            if [name, kind, revision, date].iter().all(|s| {
                !s.is_empty()
                    && s.bytes()
                        .all(|x| x.is_ascii_uppercase() || x.is_ascii_digit() || x == b'_')
            }) =>
        {
            Ok(*gen)
        }
        _ => Err("unsupported firmware".into()),
    }
}

#[cfg(unix)]
pub fn install(app: &str, input: &str, output: &str) -> Result<()> {
    use std::{process::Command, time::Instant};
    let started = Instant::now();
    let state = Command::new("/system/bin/getprop")
        .arg("ro.build.product")
        .output()
        .map_err(|e| e.to_string())?;
    if !state.status.success() {
        return Err("cannot read product".into());
    }
    let gen = generation(
        std::str::from_utf8(&state.stdout)
            .map_err(|_| "product encoding")?
            .trim(),
    )?;
    let rules = plan(app, gen)?;
    let dex = transform(&rules, Path::new(input), Path::new("/system/framework"))?;
    let port_ms = started.elapsed().as_millis();
    let dexopt_ms = odex::install(&dex, Path::new(output))?;
    eprintln!(
        "dex-porter app={app} gen={gen} dex={} port_ms={port_ms} dexopt_ms={dexopt_ms}",
        binary::sha(&dex)
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn index_cannot_be_replaced_along_with_its_manifest() {
        let rows = "digest  plan\n".repeat(14);
        let stamp = format!(
            "DANPUNG-DNP1|{}|{}",
            env!("CARGO_PKG_VERSION"),
            binary::sha(rows.as_bytes())
        );
        let index = format!("tool  bin/lp-dex-porter\n{rows}");
        check_stamp(&index, &stamp).unwrap();
        assert!(check_stamp(&index.replacen("digest", "swapped", 1), &stamp).is_err());
        assert!(check_stamp(&index, "").is_err());
    }
    #[test]
    fn firmware_field_is_positional() {
        assert_eq!(generation("AX1.KOR.0000.V039.001.260902").unwrap(), "V039");
        assert_eq!(
            generation("CVEV.KOR.S5W_M.V040.001.261103").unwrap(),
            "V040"
        );
        for s in [
            "A.US.0000.V039.001.260902",
            "A.KOR.V040.V041.001.260902",
            "A.KOR.V040",
            "A.KOR.a/.V039.1.2",
        ] {
            assert!(generation(s).is_err());
        }
        assert!(plan("../Bluetooth", "V039").is_err());
        assert!(plan("Bluetooth", "V041").is_err());
    }
}
