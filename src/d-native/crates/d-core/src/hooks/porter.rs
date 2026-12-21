// SPDX-License-Identifier: GPL-3.0-or-later
//! preinstall에서 검증된 지문 디렉터리를 NEMESIS의 고정 pack 경로에 게시한다.
use super::{exists, invalid, read_text, regular, Dir, APPS};
use std::{
    collections::BTreeMap,
    fs,
    io::{self, Read},
    os::unix::fs::OpenOptionsExt,
    path::Path,
};

const PACKS: [&str; 2] = ["porter-v039", "porter-v040"];
const MEMBERS: [(&str, &str); 4] = [
    ("delta", "delta"),
    ("fp", "ids"),
    ("fp", "zip"),
    ("ref", "res"),
];

// Capture the required layout from the same descriptor used for admission.
// Missing files cannot distinguish a Fast package from a damaged Universal.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Layout {
    Exec,
    Native,
    Invalid,
    Scoped,
    Universal,
}

pub(super) fn layout(meta: &str, models: &str) -> Layout {
    if meta
        .lines()
        .filter_map(|l| l.split_once('='))
        .any(|(k, v)| k.trim() == "tool" && v.trim() == "bin/lp-dex-porter")
    {
        return if models.split(',').any(|m| m == "*_kr") && native_sections(meta) {
            Layout::Native
        } else {
            Layout::Invalid
        };
    }
    let mut patch = false;
    for raw in meta.lines() {
        let line = raw.trim();
        if line.starts_with('[') {
            patch = line.starts_with("[patch.") && line.ends_with(']');
            continue;
        }
        let Some((key, value)) = line.split_once('=') else {
            continue;
        };
        if patch
            && matches!(
                (key.trim(), value.trim()),
                ("engine", "dex") | ("pack", "files/porter")
            )
        {
            return if models.split(',').any(|m| m == "*_kr") {
                Layout::Universal
            } else {
                Layout::Scoped
            };
        }
    }
    Layout::Exec
}

// The native DEX tool owns all seven application slots or none of them.
fn native_sections(meta: &str) -> bool {
    let mut seen = std::collections::BTreeSet::new();
    for section in meta.split('[') {
        let Some((head, body)) = section.split_once(']') else {
            continue;
        };
        let native = body.lines().any(|line| {
            line.split_once('=')
                .is_some_and(|(k, v)| k.trim() == "tool" && v.trim() == "bin/lp-dex-porter")
        });
        let Some(i) = head
            .strip_prefix("patch.")
            .and_then(|n| n.parse::<usize>().ok())
        else {
            if native {
                return false;
            }
            continue;
        };
        if !(5..=11).contains(&i) {
            if native {
                return false;
            }
            continue;
        }
        let mut keys = BTreeMap::new();
        for line in body.lines() {
            if let Some((k, v)) = line.split_once('=') {
                if keys.insert(k.trim(), v.trim()).is_some() {
                    return false;
                }
            }
        }
        let Some(app) = keys.get("args").and_then(|a| a.strip_prefix("odex ")) else {
            return false;
        };
        if !native
            || keys.get("engine") != Some(&"exec")
            || keys.get("target").copied() != Some(format!("/system/app/{app}.odex").as_str())
            || ["optional", "pack", "app"]
                .iter()
                .any(|k| keys.contains_key(k))
            || !APPS.contains(&app)
            || !seen.insert((i, app))
        {
            return false;
        }
    }
    seen.len() == APPS.len()
        && (5..=11).all(|n| seen.iter().any(|(i, _)| *i == n))
        && APPS.iter().all(|a| seen.iter().any(|(_, app)| a == app))
}

fn hash_matches(expected: &str, digest: [u8; 32]) -> bool {
    let hex = b"0123456789abcdef";
    let expected = expected.as_bytes();
    expected.len() == 64
        && digest
            .iter()
            .zip(expected.as_chunks::<2>().0)
            .all(|(&b, &pair)| pair == [hex[usize::from(b >> 4)], hex[usize::from(b & 15)]])
}

// A single buffer covers both generations. A short read or data beyond the
// length observed on the open file is an error, even for the inactive pack.
const CHUNK: usize = 32 * 1024;
const _: () = assert!(CHUNK > 0 && CHUNK.is_multiple_of(64));

fn file_digest(path: &Path, buf: &mut [u8; CHUNK]) -> io::Result<[u8; 32]> {
    if !regular(path) {
        return Err(invalid());
    }
    let mut file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(crate::ctl::NOFOLLOW | 0x800)
        .open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() {
        return Err(invalid());
    }
    let mut left = meta.len();
    let mut hash = d_common::Sha256Blocks::default();
    while left >= CHUNK as u64 {
        file.read_exact(buf)?;
        hash.update(buf.as_chunks::<64>().0);
        left -= CHUNK as u64;
    }
    let tail = &mut buf[..left as usize];
    file.read_exact(tail)?;
    if file.read(&mut [0])? != 0 {
        return Err(invalid());
    }
    Ok(hash.finish(tail))
}

fn check_pack(
    root: &Path,
    prefix: &str,
    sums: &mut BTreeMap<&str, &str>,
    buf: &mut [u8; CHUNK],
) -> io::Result<()> {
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
            if !hash_matches(sum, file_digest(&file, buf)?) {
                return Err(invalid());
            }
        }
    }
    Ok(())
}

pub(super) fn activate(pkg: &Path, product: &str, layout: Layout) -> io::Result<()> {
    // Native verifies the complete set below. Only a legacy layout may
    // publish a generation-specific Java pack.
    let selected = if layout == Layout::Native {
        d_common::firmware::domestic(product).ok_or_else(invalid)?;
        None
    } else {
        Some(match product.split('.').nth(3) {
            Some("V039") => PACKS[0],
            Some("V040") => PACKS[1],
            _ => return Err(invalid()),
        })
    };
    let files = pkg.join("files");
    let native = files.join("dex-native");
    let tool = pkg.join("bin/lp-dex-porter");
    let list = files.join("porter-packs.sha256");
    let active = files.join("porter");
    let staged = exists(&list) || PACKS.iter().any(|p| exists(&files.join(p)));
    if layout == Layout::Invalid || (layout != Layout::Native && (exists(&native) || exists(&tool)))
    {
        return Err(invalid());
    }
    let list = if layout == Layout::Native {
        if staged || exists(&active) || exists(&pkg.join("patches")) {
            return Err(invalid());
        }
        native.join("SHA256SUMS")
    } else {
        list
    };
    if layout == Layout::Exec {
        return if staged || exists(&active) {
            Err(invalid())
        } else {
            Ok(())
        };
    }
    if !staged && layout != Layout::Native {
        if layout == Layout::Universal {
            return Err(invalid());
        }
        // A model-specific direct pack may include per-app overrides. Require
        // its four inputs per app, without applying the split-pack file counts.
        for (group, ext) in MEMBERS {
            let dir = active.join(group);
            Dir::open(&dir)?;
            for app in APPS {
                if !regular(&dir.join(format!("{app}.{ext}"))) {
                    return Err(invalid());
                }
            }
        }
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
        .is_some_and(|pin| hash_matches(pin, d_common::sha256(index.as_bytes())))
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
    let published = exists(&active);
    let mut buf = Box::new([0u8; CHUNK]);
    if layout == Layout::Native {
        Dir::open(&native)?;
        Dir::open(&pkg.join("bin"))?;
        if fs::read_dir(&native)?.count() != 3 || manifest.lines().any(|l| l.starts_with("odex|")) {
            return Err(invalid());
        }
        let sum = sums.remove("bin/lp-dex-porter").ok_or_else(invalid)?;
        if !hash_matches(sum, file_digest(&tool, &mut buf)?) {
            return Err(invalid());
        }
        for generation in ["V039", "V040"] {
            let dir = native.join(generation);
            Dir::open(&dir)?;
            if fs::read_dir(&dir)?.count() != APPS.len() {
                return Err(invalid());
            }
            for app in APPS {
                let name = format!("files/dex-native/{generation}/{app}.dnp");
                let sum = sums.remove(name.as_str()).ok_or_else(invalid)?;
                if !hash_matches(sum, file_digest(&pkg.join(name), &mut buf)?) {
                    return Err(invalid());
                }
            }
        }
        return if sums.is_empty() {
            Ok(())
        } else {
            Err(invalid())
        };
    }
    let selected = selected.ok_or_else(invalid)?;
    for pack in PACKS {
        let source = files.join(pack);
        if pack == selected && published {
            if exists(&source) {
                return Err(invalid());
            }
            check_pack(&active, pack, &mut sums, &mut buf)?;
        } else {
            check_pack(&source, pack, &mut sums, &mut buf)?;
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
    fn digest_accepts_exact_blocks_and_rejects_links_and_directories() {
        let root = std::env::temp_dir().join(format!("dp-chunk-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let path = root.join("pack");
        let link = root.join("alias");
        let mut buf = [0; CHUNK];
        for len in [0, CHUNK - 1, CHUNK, CHUNK + 1, 2 * CHUNK + 56] {
            let data: Vec<_> = (0..len).map(|n| (n % 251) as u8).collect();
            fs::write(&path, &data).unwrap();
            assert_eq!(
                file_digest(&path, &mut buf).unwrap(),
                d_common::sha256(&data)
            );
        }
        std::os::unix::fs::symlink(&path, &link).unwrap();
        assert!(file_digest(&link, &mut buf).is_err());
        assert!(file_digest(&root, &mut buf).is_err());
        fs::remove_file(link).unwrap();
        fs::remove_file(path).unwrap();
        fs::remove_dir(root).unwrap();
    }

    #[test]
    fn patch_kind_does_not_depend_on_files_or_description_text() {
        let models = "neev_kr,*_kr";
        assert_eq!(
            layout("[app.0]\nengine=dex\n[patch.5]\nengine=exec", models),
            Layout::Exec
        );
        assert_eq!(
            layout("[patch.5]\r\n engine = dex \r\n", models),
            Layout::Universal
        );
        assert_eq!(
            layout("[patch.5]\npack=files/porter", models),
            Layout::Universal
        );
        assert_eq!(layout("[patch.5]\nengine=dex", "neev_kr"), Layout::Scoped);
    }

    #[test]
    fn native_requires_all_apps_both_generations_and_no_other_pack() {
        let mut descriptor = String::new();
        for (n, app) in APPS.iter().enumerate() {
            writeln!(descriptor,"[patch.{}]\ntarget=/system/app/{app}.odex\nengine=exec\ntool=bin/lp-dex-porter\nargs=odex {app}",5+n).unwrap();
        }
        assert_eq!(layout(&descriptor, "*_kr"), Layout::Native);
        for bad in [
            descriptor.replacen("bin/lp-dex-porter", "bin/lp-danpung", 1),
            descriptor.replacen("engine=exec", "engine=dex", 1),
            descriptor.replace("patch.6", "patch.7"),
            descriptor.replace("Bluetooth", "Iap2ServerApp"),
            format!("{descriptor}optional=1\n"),
        ] {
            assert_eq!(layout(&bad, "*_kr"), Layout::Invalid);
        }
        let product = "NEEV.KOR.0000.V039.001.260902";
        let pkg = std::env::temp_dir().join(format!("dp-native-dex-{}", std::process::id()));
        fs::create_dir(&pkg).unwrap();
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        let _cleanup = Cleanup(pkg.clone());
        let mut rows = String::new();
        let mut write = |name: &str| {
            let path = pkg.join(name);
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(&path, name).unwrap();
            writeln!(rows, "{}  {name}", digest(name.as_bytes())).unwrap();
        };
        write("bin/lp-dex-porter");
        for generation in ["V039", "V040"] {
            for app in APPS {
                write(&format!("files/dex-native/{generation}/{app}.dnp"));
            }
        }
        fs::create_dir_all(pkg.join("files/lp")).unwrap();
        fs::write(
            pkg.join("files/lp/manifest-dex.txt"),
            format!("porter-pack={}\n", digest(rows.as_bytes())),
        )
        .unwrap();
        fs::write(pkg.join("files/dex-native/SHA256SUMS"), rows).unwrap();
        activate(&pkg, product, Layout::Native).unwrap();
        assert!(activate(&pkg, product, Layout::Exec).is_err());
        for product in ["NEEV.KOR.0000.V041.001.261103", "NEEV.KOR.S5W_M.V036.001.251027"] {
            activate(&pkg, product, Layout::Native).unwrap();
            assert!(!pkg.join("files/porter").exists());
            assert!(activate(&pkg, product, Layout::Exec).is_err());
            assert!(activate(&pkg, product, Layout::Universal).is_err());
        }
        assert!(activate(&pkg, "NEEV.KOR.0000.V04x.001.261103", Layout::Native).is_err());
        let name = "files/dex-native/V040/Bluetooth.dnp";
        fs::write(pkg.join(name), "bad").unwrap();
        assert!(activate(&pkg, "NEEV.KOR.0000.V041.001.261103", Layout::Native).is_err());
        assert!(activate(&pkg, product, Layout::Native).is_err());
        fs::remove_file(pkg.join(name)).unwrap();
        assert!(activate(&pkg, product, Layout::Native).is_err());
        fs::write(pkg.join(name), name).unwrap();
        activate(&pkg, product, Layout::Native).unwrap();
        fs::create_dir(pkg.join("patches")).unwrap();
        assert!(activate(&pkg, product, Layout::Native).is_err());
    }

    #[test]
    fn preinstall_selects_and_rechecks_the_exact_pack() {
        for (product, expected, other) in [
            (
                "CVEV.KOR.0000.V039.001.260902",
                "porter-v039",
                "CVEV.KOR.0000.V040.001.261103",
            ),
            (
                "CVEV.KOR.0000.V040.001.261103",
                "porter-v040",
                "CVEV.KOR.0000.V039.001.260902",
            ),
            (
                "CEEV.KOR.S5W_M.V040.002.270101",
                "porter-v040",
                "NEEV.KOR.0000.V039.001.260902",
            ),
            (
                "NEEV.KOR.0000.V040.001.261103",
                "porter-v040",
                "NEEV.KOR.0000.V039.001.260902",
            ),
            (
                "CVEV.KOR.V040.V039.002.270101",
                "porter-v039",
                "CVEV.KOR.0000.V040.001.261103",
            ),
        ] {
            let pkg =
                std::env::temp_dir().join(format!("dp-porter-{}-{product}", std::process::id()));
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
            assert!(activate(&pkg, product, Layout::Universal).is_err());
            assert!(!files.join("porter").exists());
            fs::write(files.join(&name), &name).unwrap();
            assert!(activate(&pkg, "CVEV.KOR.0000.V041.001.270101", Layout::Universal).is_err());
            assert!(!files.join("porter").exists());
            activate(&pkg, product, Layout::Universal).unwrap();
            assert_eq!(
                fs::read_to_string(files.join("porter").join(rel)).unwrap(),
                name
            );
            activate(&pkg, product, Layout::Universal).unwrap();
            assert!(activate(&pkg, other, Layout::Universal).is_err());
            assert!(activate(&pkg, product, Layout::Exec).is_err());

            // A full active directory without an index is valid only for a
            // direct scoped pack. Never silently reclassify a damaged split pack.
            fs::remove_file(files.join("porter-packs.sha256")).unwrap();
            let other = if expected == PACKS[0] {
                PACKS[1]
            } else {
                PACKS[0]
            };
            fs::rename(files.join(other), pkg.join("held")).unwrap();
            assert!(activate(&pkg, product, Layout::Universal).is_err());
            assert!(activate(&pkg, product, Layout::Exec).is_err());
            activate(&pkg, product, Layout::Scoped).unwrap();
            fs::remove_file(files.join("porter").join(rel)).unwrap();
            assert!(activate(&pkg, product, Layout::Scoped).is_err());
        }
    }
}
