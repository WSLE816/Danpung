// SPDX-License-Identifier: GPL-3.0-or-later
//! preinstall에서 검증된 지문 디렉터리를 NEMESIS의 고정 pack 경로에 게시한다.
use super::{APPS, Dir, exists, invalid, read_text, regular};
use std::{collections::BTreeMap, fs, io, path::Path};

const PACKS: [&str; 2] = ["porter-v039", "porter-v040"];
const MEMBERS: [(&str, &str); 4] = [
    ("delta", "delta"),
    ("fp", "ids"),
    ("fp", "zip"),
    ("ref", "res"),
];

fn hash_matches(expected: &str, data: &[u8]) -> bool {
    let hex = b"0123456789abcdef";
    let expected = expected.as_bytes();
    expected.len() == 64
        && d_common::sha256(data)
            .iter()
            .zip(expected.chunks_exact(2))
            .all(|(&b, pair)| pair == [hex[usize::from(b >> 4)], hex[usize::from(b & 15)]])
}

fn check_pack(root: &Path, prefix: &str, sums: &mut BTreeMap<&str, &str>) -> io::Result<()> {
    Dir::open(root)?;
    if fs::read_dir(root)?.count() != 3 {
        return Err(invalid());
    }
    for (group, count) in [("delta", 7), ("fp", 14), ("ref", 7)] {
        let subdir = root.join(group);
        Dir::open(&subdir)?;
        if fs::read_dir(&subdir)?.count() != count {
            return Err(invalid());
        }
    }
    for app in APPS {
        for (group, ext) in MEMBERS {
            let rel = format!("{group}/{app}.{ext}");
            let sum = sums
                .remove(format!("{prefix}/{rel}").as_str())
                .ok_or_else(invalid)?;
            let file = root.join(rel);
            if !regular(&file) || !hash_matches(sum, &fs::read(file)?) {
                return Err(invalid());
            }
        }
    }
    Ok(())
}

pub(super) fn activate(pkg: &Path, product: &str) -> io::Result<()> {
    // Never fall back to another generation, even with an older, broader descriptor.
    let selected = match product.split('.').nth(3) {
        Some("V039") => PACKS[0],
        Some("V040") => PACKS[1],
        _ => return Err(invalid()),
    };
    let files = pkg.join("files");
    let list = files.join("porter-packs.sha256");
    if !exists(&list) && !PACKS.iter().any(|p| exists(&files.join(p))) {
        return Ok(());
    }
    Dir::open(&files)?;
    let index = read_text(&list, 16_384)?;
    let manifest = read_text(&files.join("lp/manifest-dex.txt"), 65_536)?;
    let mut pins = manifest
        .lines()
        .filter_map(|l| l.strip_prefix("porter-pack="));
    if !pins
        .next()
        .is_some_and(|pin| hash_matches(pin, index.as_bytes()))
        || pins.next().is_some()
    {
        return Err(invalid());
    }
    let mut sums = BTreeMap::new();
    for row in index.lines() {
        let (sum, name) = row.split_once("  ").ok_or_else(invalid)?;
        if sums.insert(name, sum).is_some() {
            return Err(invalid());
        }
    }
    let active = files.join("porter");
    let published = exists(&active);
    for pack in PACKS {
        let source = files.join(pack);
        if pack == selected && published {
            if exists(&source) {
                return Err(invalid());
            }
            check_pack(&active, pack, &mut sums)?;
        } else {
            check_pack(&source, pack, &mut sums)?;
        }
    }
    if !sums.is_empty() {
        return Err(invalid());
    }
    if !published {
        fs::rename(files.join(selected), active)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fmt::Write;

    fn digest(data: &[u8]) -> String {
        let mut hex = String::new();
        for byte in d_common::sha256(data) {
            write!(hex, "{byte:02x}").unwrap();
        }
        hex
    }

    #[test]
    fn preinstall_selects_and_rechecks_the_exact_pack() {
        for (product, expected, other) in [
            ("CVEV.KOR.0000.V039.001.260902", "porter-v039", "CVEV.KOR.0000.V040.001.261103"),
            ("CVEV.KOR.0000.V040.001.261103", "porter-v040", "CVEV.KOR.0000.V039.001.260902"),
            ("CEEV.KOR.S5W_M.V040.002.270101", "porter-v040", "NEEV.KOR.0000.V039.001.260902"),
            ("NEEV.KOR.0000.V040.001.261103", "porter-v040", "NEEV.KOR.0000.V039.001.260902"),
            ("CVEV.KOR.V040.V039.002.270101", "porter-v039", "CVEV.KOR.0000.V040.001.261103"),
        ] {
            let pkg = std::env::temp_dir().join(format!("dp-porter-{}-{product}", std::process::id()));
            fs::create_dir(&pkg).unwrap();
            struct Cleanup(std::path::PathBuf);
            impl Drop for Cleanup {
                fn drop(&mut self) {
                    let _ = fs::remove_dir_all(&self.0);
                }
            }
            let _cleanup = Cleanup(pkg.clone());
            let files = pkg.join("files");
            fs::create_dir_all(files.join("lp")).unwrap();
            let mut rows = String::new();
            for pack in PACKS {
                for app in APPS {
                    for (group, ext) in MEMBERS {
                        let name = format!("{pack}/{group}/{app}.{ext}");
                        let file = files.join(&name);
                        fs::create_dir_all(file.parent().unwrap()).unwrap();
                        fs::write(&file, name.as_bytes()).unwrap();
                        writeln!(rows, "{}  {name}", digest(name.as_bytes())).unwrap();
                    }
                }
            }
            fs::write(files.join("porter-packs.sha256"), &rows).unwrap();
            fs::write(
                files.join("lp/manifest-dex.txt"),
                format!("porter-pack={}\n", digest(rows.as_bytes())),
            )
            .unwrap();
            let rel = "fp/HKMC_DiPO.ids";
            let name = format!("{expected}/{rel}");
            fs::write(files.join(&name), b"wrong").unwrap();
            assert!(activate(&pkg, product).is_err());
            assert!(!files.join("porter").exists());
            fs::write(files.join(&name), &name).unwrap();
            assert!(activate(&pkg, "CVEV.KOR.0000.V041.001.270101").is_err());
            assert!(!files.join("porter").exists());
            activate(&pkg, product).unwrap();
            assert_eq!(
                fs::read_to_string(files.join("porter").join(rel)).unwrap(),
                name
            );
            activate(&pkg, product).unwrap();
            assert!(activate(&pkg, other).is_err());
        }
    }
}
