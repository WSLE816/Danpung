// SPDX-License-Identifier: GPL-3.0-or-later
//! Pin a complete stock cohort, not seven independently matching ODEX files.
use super::{digest, read, Result};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    path::Path,
};
pub const APPS: [&str; 7] = [
    "HKMC_GPM",
    "HKMC_DiPO",
    "HKMC_Navi_ExSL",
    "Iap2ServerApp",
    "PhoneProjection",
    "Bluetooth",
    "HKMC_BtSettings",
];
const MODELS: [&str; 8] = [
    "neev", "ax1", "ceev", "nx4", "neev040", "ax1040", "nx4040", "cvev040",
];
type Map<'a> = BTreeMap<&'a str, &'a str>;

pub struct Catalog<'a> {
    files: Map<'a>,
    apps: BTreeMap<(&'a str, &'a str), (&'a str, &'a str, &'a str)>,
    fw: BTreeMap<(&'a str, &'a str), &'a str>,
}
pub enum Route<'a> {
    Fast { path: String, target: &'a str },
    Port,
}

pub fn generation(key: &str) -> Result<&'static str> {
    if !MODELS.contains(&key) {
        return Err("unrecognized profile".into());
    }
    Ok(if key.ends_with("040") { "V040" } else { "V039" })
}

fn validate(value: &str) -> Result<()> {
    if value.len() != 64
        || !value
            .bytes()
            .all(|x| x.is_ascii_digit() || (b'a'..=b'f').contains(&x))
    {
        return Err("bad SHA-256".into());
    }
    Ok(())
}
fn simple(value: &str) -> bool {
    !value.is_empty()
        && !matches!(value, "." | "..")
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"._-".contains(&c))
}

impl<'a> Catalog<'a> {
    pub fn parse(text: &'a str) -> Result<Self> {
        let mut c = Self {
            files: Map::new(),
            apps: BTreeMap::new(),
            fw: BTreeMap::new(),
        };
        for line in text.lines() {
            match line.split('\t').collect::<Vec<_>>().as_slice() {
                ["file", path, sha] if path.split('/').all(simple) => {
                    validate(sha)?;
                    if c.files.insert(path, sha).is_some() {
                        return Err("duplicate file".into());
                    }
                }
                ["app", key, gen, app, odex, apk, target]
                    if APPS.contains(app) && generation(key)? == *gen =>
                {
                    for val in [odex, apk, target] {
                        validate(val)?
                    }
                    if c.apps.insert((key, app), (odex, apk, target)).is_some() {
                        return Err("duplicate app".into());
                    }
                }
                ["fw", key, name, sha] if MODELS.contains(key) && simple(name) => {
                    validate(sha)?;
                    if c.fw.insert((key, name), sha).is_some() {
                        return Err("duplicate framework".into());
                    }
                }
                _ => return Err("unrecognized catalog row".into()),
            }
        }
        let mut expected = BTreeSet::new();
        for key in MODELS {
            if c.fw.keys().filter(|(m, _)| *m == key).count() != 43 {
                return Err("incomplete framework".into());
            }
            for app in APPS {
                let (odex, _, _) = c.apps.get(&(key, app)).ok_or("incomplete app cohort")?;
                expected.insert(format!("fast/{app}/{odex}.lpd"));
                for (dir, ext) in [
                    ("fp", "ids"),
                    ("fp", "zip"),
                    ("delta", "delta"),
                    ("ref", "res"),
                ] {
                    expected.insert(format!("pack/{}/{dir}/{app}.{ext}", generation(key)?));
                }
            }
        }
        if expected.len() != 97
            || !expected
                .iter()
                .map(String::as_str)
                .eq(c.files.keys().copied())
        {
            return Err("incomplete catalog".into());
        }
        Ok(c)
    }
    pub fn member(&self, path: &str) -> Result<Vec<u8>> {
        let expected = self.files.get(path).ok_or("unlisted member")?;
        let bytes = read(Path::new(path))?;
        if *expected != digest(&bytes) {
            return Err(format!("package integrity failure: {path}").into());
        }
        Ok(bytes)
    }
    pub fn verify_all(&self) -> Result<()> {
        for path in self.files.keys() {
            self.member(path)?;
        }
        Ok(())
    }
    pub fn route(
        &self,
        system: &Path,
        generation_id: &str,
        profile: &str,
        app: &str,
        source: &[u8],
    ) -> Result<Route<'a>> {
        if !APPS.contains(&app) || !matches!(generation_id, "V039" | "V040") {
            return Err("unsupported target".into());
        }
        let compat = profile == "compat";
        if !compat && generation(profile)? != generation_id {
            return Err("wrong firmware".into());
        }
        // The exec protocol cannot prove chain position. Never use a patched or
        // unrelated input in place of the stock file on an untested chain.
        for name in APPS {
            let odex = read(&system.join(format!("app/{name}.odex")))?;
            if name == app && odex != source {
                return Err("non-stock input or overlapping package".into());
            }
            let apk = read(&system.join(format!("app/{name}.apk")))?;
            if !odex.starts_with(b"dey\n") || !apk.starts_with(b"PK\x03\x04") {
                return Err("invalid APK or ODEX".into());
            }
            if !compat {
                let (o, a, _) = self.apps[&(profile, name)];
                if digest(&odex) != o || digest(&apk) != a {
                    return Err(format!("registered input changed: {name}").into());
                }
            }
        }
        let fw = system.join("framework");
        if compat {
            for name in [
                "core.odex",
                "framework.odex",
                "automotive.odex",
                "com.broadcom.bt.jar",
            ] {
                read(&fw.join(name))?;
            }
            return Ok(Route::Port);
        }
        let mut actual = BTreeSet::new();
        for e in fs::read_dir(&fw)? {
            let e = e?;
            if e.file_type()?.is_symlink() {
                return Err("framework symlink".into());
            }
            if e.file_type()?.is_file() {
                let name = e.file_name().into_string().map_err(|_| "bad filename")?;
                // Stock extraction excludes resource-only JARs paired with boot ODEX.
                // Only accept such a companion of an already pinned basename.
                if let Some(base) = name.strip_suffix(".jar") {
                    if self
                        .fw
                        .contains_key(&(profile, format!("{base}.odex").as_str()))
                        && !self.fw.contains_key(&(profile, name.as_str()))
                    {
                        continue;
                    }
                }
                let sha = self
                    .fw
                    .get(&(profile, name.as_str()))
                    .ok_or("unknown framework file")?;
                if digest(&read(&e.path())?) != *sha {
                    return Err("registered framework changed".into());
                }
                actual.insert(name);
            }
        }
        if actual.len() != 43 {
            return Err("missing framework input".into());
        }
        let (o, _, target) = self.apps[&(profile, app)];
        Ok(Route::Fast {
            path: format!("fast/{app}/{o}.lpd"),
            target,
        })
    }
}
