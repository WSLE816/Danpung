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
// The digest alone does that. A release number here would only rebuild an
// unchanged porter.
fn check_stamp(index: &str, stamp: &str) -> Result<()> {
    let (tool, rows) = index.split_once('\n').ok_or("empty native index")?;
    if !tool.ends_with("  bin/lp-dex-porter") || rows.lines().count() != 14 {
        return Err("incomplete rule set".into());
    }
    let expected = format!("DANPUNG-DNP1|{}", binary::sha(rows.as_bytes()));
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
    let dex = transform(&rules, Path::new(stock), Path::new(fw))?.dex;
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
// LivePatch starts a separate process for each exec operation. Keep the exact
// input alive through the shared dexopt publisher, without rereading stock.
static INSTALL: std::sync::OnceLock<crate::Ported> = std::sync::OnceLock::new();

/// KitKat retains the original SHA-1, DEX header layout and class table.
/// It updates the Adler checksum, rewrites bytecode and marks class access flags.
/// A deferred class is not necessarily invalid (some need app shared libraries).
#[cfg(unix)]
fn check_output(source: &crate::Ported, output: &binary::Odex<'_>) -> Result<(usize, usize)> {
    let dex = &source.dex;
    if dex.len() != output.dex.len()
        || binary::part(dex, 12, 100)? != binary::part(output.dex, 12, 100)?
    {
        return Err("dexopt input signature or layout mismatch".into());
    }
    if source.boot.len() != 16
        || source
            .boot
            .iter()
            .map(|(n, s)| (n.as_str(), s.as_slice()))
            .ne(output.deps.iter().copied())
    {
        return Err("dexopt boot dependency mismatch".into());
    }
    let count = binary::uint(dex, 96)?;
    let offset = binary::uint(dex, 100)?;
    if !(1..=65536).contains(&count) || offset < 112 || !offset.is_multiple_of(4) {
        return Err("dexopt class range".into());
    }
    let before = binary::part(dex, offset, count * 32)?;
    let after = binary::part(output.dex, offset, count * 32)?;
    let mut verified = 0;
    for (a, b) in before
        .as_chunks::<32>()
        .0
        .iter()
        .zip(after.as_chunks::<32>().0)
    {
        let flags = binary::int(b, 4)?;
        if a[..4] != b[..4] || a[8..] != b[8..] || (flags ^ binary::int(a, 4)?) & !0x30000 != 0 {
            return Err("dexopt class definition changed".into());
        }
        verified += usize::from(flags & 0x10000 != 0);
    }
    if verified == 0 {
        return Err("dexopt did not preverify any class".into());
    }
    Ok((count, verified))
}

#[cfg(unix)]
fn check_readback(mut file: &std::fs::File, expected: &[u8]) -> std::io::Result<()> {
    use std::io::{Read, Seek};
    file.rewind()?;
    let mut buf = [0; 16384];
    for block in expected.chunks(buf.len()) {
        let bytes = &mut buf[..block.len()];
        file.read_exact(bytes)?;
        if bytes != block {
            return Err(std::io::Error::other("read-back mismatch"));
        }
    }
    if file.read(&mut buf[..1])? != 0 {
        return Err(std::io::Error::other("read-back length changed"));
    }
    Ok(())
}

#[cfg(unix)]
fn publish(path: &Path, data: &[u8]) -> Result<()> {
    use std::{
        fs,
        io::Write,
        os::unix::fs::{MetadataExt, OpenOptionsExt},
    };
    // No partial output if dexopt, ODEX validation or read-back fails.
    let source = INSTALL.get().ok_or("no dexopt input")?;
    let (count, verified) = check_output(source, &binary::odex(data)?)?;
    let _ = writeln!(
        std::io::stderr().lock(),
        "dex-porter classes={count} verified={verified} deferred={}",
        count - verified
    );
    let dir = path.parent().ok_or("no output parent")?;
    let tmp = dir.join(format!(".lp-dex-porter.{}", std::process::id()));
    let mut file = fs::OpenOptions::new()
        .create_new(true)
        .read(true)
        .write(true)
        .mode(0o600)
        .open(&tmp)
        .map_err(|e| e.to_string())?;
    let result = (|| -> std::io::Result<()> {
        file.write_all(data)?;
        file.sync_all()?;
        check_readback(&file, data)?;
        let actual = file.metadata()?;
        let entry = fs::symlink_metadata(&tmp)?;
        if actual.nlink() != 1 || entry.dev() != actual.dev() || entry.ino() != actual.ino() {
            return Err(std::io::Error::other("output entry changed"));
        }
        fs::rename(&tmp, path)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    result.map_err(|e| e.to_string())
}

fn generation(product: &str) -> Result<&str> {
    crate::firmware::domestic(product)
        .map(|[_, _, generation, _, _]| generation)
        .ok_or_else(|| "invalid domestic firmware product".into())
}

fn agree<T: Eq>(a: Result<T>, b: Result<T>) -> Result<(&'static str, T)> {
    match (a, b) {
        (Ok(a), Ok(b)) if a == b => Ok(("both", a)),
        (Ok(_), Ok(_)) => Err("two different valid outputs".into()),
        (Ok(a), Err(_)) => Ok(("V039", a)),
        (Err(_), Ok(b)) => Ok(("V040", b)),
        (Err(a), Err(b)) => Err(format!("no compatible recipe (V039: {a}, V040: {b})")),
    }
}

// A stock read, framework failure, bad index or serialization error is fatal.
// Only a rule mismatch may disqualify one candidate without stopping the other.
// Every firmware including V039/V040 must prove the role and layout of this
// individual app. The label only orders the attempts, never breaks a tie.
fn select(app: &str, gen: &str, file: &Path, fw: &Path) -> Result<(&'static str, crate::Ported)> {
    let a = plan(app, "V039")?;
    let b = plan(app, "V040")?;
    if a == b {
        return Ok(("both", transform(&a, file, fw)?));
    }
    let raw = binary::read(file)?;
    // Probe the less likely layout first. A failed preparation leaves the
    // normalized classes untouched, saving a second framework decode on cars
    // whose label matches the layout. A successful preparation has private
    // edits, so always start the other probe from the original bytes.
    let reverse = gen == "V039";
    let (first, second) = if reverse { (&b, &a) } else { (&a, &b) };
    let mut src = crate::decode_stock(&raw, fw)?;
    let left = match src
        .pool
        .try_extend(|p| crate::rules::prepare(p, &src.classes, first))
    {
        Err(reason) => Err(reason),
        Ok(prepared) => {
            let result = match crate::rules::apply_prepared(&src.pool, &mut src.classes, prepared) {
                Err(reason) => Err(reason),
                Ok(()) => Ok(src.finish()?),
            };
            src = crate::decode_stock(&raw, fw)?;
            result
        }
    };
    drop(raw);
    let right = match crate::rules::apply(&mut src.pool, &mut src.classes, second) {
        Err(reason) => Err(reason),
        Ok(()) => Ok(src.finish()?),
    };
    if reverse {
        agree(right, left)
    } else {
        agree(left, right)
    }
}

pub fn verify_product(app: &str, product: &str, file: &str, fw: &str) -> Result<()> {
    let gen = generation(product)?;
    let (recipe, ported) = select(app, gen, Path::new(file), Path::new(fw))?;
    use std::io::Write as _;
    writeln!(
        std::io::stderr().lock(),
        "dex-porter app={app} gen={gen} recipe={recipe}"
    )
    .map_err(|e| e.to_string())?;
    std::io::stdout()
        .lock()
        .write_all(&ported.dex)
        .map_err(|e| e.to_string())
}

#[cfg(unix)]
pub fn install(app: &str, input: &str, output: &str) -> Result<()> {
    use std::{io::Write as _, process::Command, time::Instant};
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
    let (recipe, ported) = select(app, gen, Path::new(input), Path::new("/system/framework"))
        .map_err(|e| format!("app={app} gen={gen} {e}"))?;
    INSTALL
        .set(ported)
        .map_err(|_| "multiple dexopt invocations")?;
    let dex = &INSTALL.get().ok_or("no dexopt input")?.dex;
    let port_ms = started.elapsed().as_millis();
    let dexopt_ms = odex::install(dex, Path::new(output))?;
    let _ = writeln!(std::io::stderr().lock(),
        "dex-porter app={app} gen={gen} recipe={recipe} dex={} port_ms={port_ms} dexopt_ms={dexopt_ms}",
        binary::sha(dex)
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(unix)]
    #[test]
    fn dexopt_must_preserve_input_identity_and_class_layout() {
        let mut dex = vec![0; 112 + 2 * 32];
        dex[96] = 2;
        dex[100] = 112;
        let boot: Vec<_> = (0..16)
            .map(|i| (format!("boot{i}.odex"), vec![i; 20]))
            .collect();
        let ported = crate::Ported { dex, boot };
        let mut optimized = ported.dex.clone();
        optimized[118] = 3;
        let deps: Vec<_> = ported
            .boot
            .iter()
            .map(|(n, s)| (n.as_str(), s.as_slice()))
            .collect();
        let check = |bytes: &[u8]| {
            check_output(
                &ported,
                &binary::Odex {
                    dex: bytes,
                    deps: deps.clone(),
                },
            )
        };
        assert_eq!(check(&optimized).unwrap(), (2, 1));
        for i in [12, 32, 96, 112, 120, 144] {
            let mut wrong = optimized.clone();
            wrong[i] ^= 1;
            assert!(check(&wrong).is_err());
        }
        assert!(check(&ported.dex).is_err());
        let mut invalid = binary::Odex {
            dex: &optimized,
            deps,
        };
        invalid.deps.swap(0, 1);
        assert!(check_output(&ported, &invalid).is_err());
        invalid.deps.swap(0, 1);
        invalid.deps[0].1 = &[0xff; 20];
        assert!(check_output(&ported, &invalid).is_err());
    }

    #[cfg(unix)]
    #[test]
    fn readback_checks_tail_and_exact_length() {
        let path = std::env::temp_dir().join(format!("dp-readback-{}", std::process::id()));
        let mut file = std::fs::File::create_new(&path).unwrap();
        std::fs::remove_file(&path).unwrap();
        let mut data = vec![42u8; 32769];
        std::io::Write::write_all(&mut file, &data).unwrap();
        check_readback(&file, &data).unwrap();
        assert!(check_readback(&file, &data[..32768]).is_err());
        data[32768] = 0;
        assert!(check_readback(&file, &data).is_err());
        data[32768] = 42;
        data.push(0);
        assert!(check_readback(&file, &data).is_err());
    }

    #[test]
    fn index_cannot_be_replaced_along_with_its_manifest() {
        let rows = "digest  plan\n".repeat(14);
        let digest = binary::sha(rows.as_bytes());
        let stamp = format!("DANPUNG-DNP1|{digest}");
        let index = format!("tool  bin/lp-dex-porter\n{rows}");
        check_stamp(&index, &stamp).unwrap();
        assert!(check_stamp(&index.replacen("digest", "swapped", 1), &stamp).is_err());
        let other = format!("DANPUNG-DNP1|{}", binary::sha(b"other rules"));
        let old = format!("DANPUNG-DNP1|1.0.3-r4|{digest}");
        for stamp in ["", other.as_str(), old.as_str()] {
            assert!(check_stamp(&index, stamp).is_err());
        }
    }
    #[test]
    fn probe_accepts_only_a_unique_result() {
        let bad = || Err::<u8, _>("missing".to_string());
        assert_eq!(agree(Ok(1), bad()).unwrap(), ("V039", 1));
        assert_eq!(agree(bad(), Ok(2)).unwrap(), ("V040", 2));
        assert_eq!(agree(Ok(2), Ok(2)).unwrap(), ("both", 2));
        assert!(agree(Ok(1), Ok(2)).is_err());
        assert!(agree(bad(), bad()).is_err());
    }

    #[test]
    fn firmware_field_is_positional() {
        assert_eq!(generation("NEEV.KOR.0000.V041.001.270101").unwrap(), "V041");
        assert_eq!(generation("AX1.KOR.S5W_M.V038.001.260602").unwrap(), "V038");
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
