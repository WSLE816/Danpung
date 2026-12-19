// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::collections::{BTreeMap, BTreeSet};
use std::os::unix::process::ExitStatusExt;
use std::time::Instant;

enum Output {
    Pinned,
    Chain,
    Missing,
    Bad,
}

fn md5(s: &str) -> bool {
    s.len() == 32 && s.bytes().all(|b| b.is_ascii_hexdigit())
}
fn pin(spec: &str, stock: &str) -> Result<Option<String>, ()> {
    if md5(spec) {
        return Ok(Some(spec.to_ascii_lowercase()));
    }
    if !md5(stock) {
        return Err(());
    }
    let pairs = spec
        .strip_prefix("assembly:")
        .or_else(|| spec.strip_prefix("audio:"))
        .ok_or(())?;
    let mut found = None;
    let mut seen = BTreeSet::new();
    for pair in pairs.split(',').filter(|_| !pairs.is_empty()) {
        let (src, dest) = pair.split_once(':').ok_or(())?;
        if !md5(src) || !md5(dest) || !seen.insert(src.to_ascii_lowercase()) {
            return Err(());
        }
        if src.eq_ignore_ascii_case(stock) {
            found = Some(dest.to_ascii_lowercase());
        }
    }
    Ok(found)
}
fn package_ok(rows: &str) -> bool {
    let mut ok = false;
    for row in rows.lines() {
        let mut cols = row.splitn(3, '\t');
        let _ = cols.next();
        let state = cols.next().unwrap_or("").to_ascii_lowercase();
        let lower = row.to_ascii_lowercase();
        if ["failed", "damaged"]
            .iter()
            .any(|s| state.contains(s) || lower.split_whitespace().any(|w| w == *s))
        {
            return false;
        }
        ok |= state.contains("active")
            || state.contains("applied")
            || matches!(state.as_str(), "ok" | "done" | "patched")
            || lower
                .split_whitespace()
                .any(|w| matches!(w, "active" | "applied" | "ok"));
    }
    ok
}
// Package directory names may be locally chosen. Only emit documented public IDs.
// Keep active owners outside this catalog visible as 'unknown', even for valid ASCII names.
fn public_peer(name: &std::ffi::OsStr) -> &'static str {
    const PUBLIC: &[&str] = &[
        "JMK", "jmk", "jmk-autoplay", "jmk-autoplay-hud", "jmk-wifi", "jmk-map-menu",
        "jmk-ambient-sound", "hmgapi", "hmgapi.wireless-carplay-aa", "hmgapi.wireless-carplay-aa-neev-kor",
        "korea.projection", "danpung.manager", "wireless.projection", "enhanced.projection",
        "wireless.carplay.aa", "wireless.cp.aa.neev.kor", "carplay.session", "carplay.ultra.lite",
        "projection.tbt", "wireless.carplay.bt", "carplay.wifi.audio", "carplay.debuglog",
        "projection.cardata", "leafia.kr.capture", "leafia.ioniq5.kr.combined.tbt",
        "leafia.ioniq5.kr.wired.tbt", "usbwifi.hotspot", "usb-handler",
    ];
    let id = name.to_str();
    PUBLIC.iter().copied().find(|name| Some(*name) == id).unwrap_or("unknown")
}

fn tracks_owners(target: &str) -> bool {
    (target.starts_with("/system/lib/") && target.ends_with(".so"))
        || (target.starts_with("/system/") && (target.ends_with(".odex") || target.ends_with(".apk")))
}

#[derive(Default)]
struct Owners {
    danpung: bool,
    uncertain: bool,
    peers: BTreeSet<&'static str>,
}

fn owners(targets: &str) -> (BTreeMap<&str, Owners>, bool) {
    let mut index: BTreeMap<_, _> = targets.lines()
        .filter_map(|row| row.split_ascii_whitespace().nth(1))
        .filter(|target| tracks_owners(target))
        .map(|target| (target, Owners::default()))
        .collect();
    let root = path("/data/nemesis/livepatch/pkg");
    if !collect::clean(&root) {
        return (index, false);
    }
    let Ok(dirs) = fs::read_dir(root) else {
        return (index, false);
    };
    let mut complete = true;
    for dir in dirs {
        let Ok(dir) = dir else {
            complete = false;
            continue;
        };
        let p = dir.path();
        if p.is_symlink() {
            complete = false;
            continue;
        }
        if !p.is_dir() {
            continue;
        }
        let status = p.join("status");
        if !regular(&status) {
            complete = false;
            continue;
        }
        let Ok(data) = fs::read_to_string(&status) else {
            complete = false;
            continue;
        };
        let name = dir.file_name();
        for row in data.lines() {
            let mut f = row.split('\t');
            let target = f.next().unwrap_or("");
            let Some(owner) = index.get_mut(target) else {
                continue;
            };
            if matches!(
                f.next(),
                Some("ok" | "active" | "applied" | "done" | "patched")
            ) {
                if name == "danpung" {
                    owner.danpung = true;
                } else {
                    owner.peers.insert(public_peer(&name));
                }
            } else {
                owner.uncertain = true;
            }
        }
    }
    (index, complete)
}

fn clean_featurexml(p: &Path) -> bool {
    regular(p)
        && fs::read_to_string(p).is_ok_and(|data| {
            !data.lines().map(str::trim).any(|row| {
                matches!(row,
        "-/system/etc/permissions/com.hkmc.software.wifihotspot.xml"|
        "-/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml"|
        "-/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml")
            })
        })
}
fn output(
    target: &str,
    spec: &str,
    single: bool,
    table: &BTreeMap<&str, (&str, &str)>,
    record_md5: &mut dyn FnMut(u128, i32),
) -> Output {
    let out = path("/data/nemesis/livepatch/out").join(target.trim_start_matches('/'));
    if !collect::clean(&out) || !regular(&out) {
        return Output::Bad;
    }
    let Some(&(stock, expected)) = table.get(target) else {
        return Output::Missing;
    };
    if spec == "-" {
        let mut magic = [0; 8];
        if fs::File::open(&out)
            .and_then(|mut f| f.read_exact(&mut magic))
            .is_err()
            || !matches!(&magic, b"dey\n035\0" | b"dey\n036\0")
        {
            return Output::Bad;
        }
    }
    if spec == "featurexml" && !clean_featurexml(&out) {
        return Output::Bad;
    }
    let start = Instant::now();
    let hash = Command::new("md5").arg(&out).output();
    let elapsed = start.elapsed().as_millis();
    let rc = hash.as_ref().ok().and_then(|o| {
        o.status.code().or_else(|| o.status.signal().map(|s| 128 + s))
    }).unwrap_or(-1);
    record_md5(elapsed, rc);
    let Ok(hash) = hash else {
        return Output::Missing;
    };
    if !hash.status.success() {
        return Output::Bad;
    }
    let got = String::from_utf8_lossy(&hash.stdout);
    if !got
        .split_whitespace()
        .next()
        .is_some_and(|v| md5(v) && v.eq_ignore_ascii_case(expected))
    {
        return Output::Bad;
    }
    if matches!(spec, "-" | "featurexml") {
        return Output::Pinned;
    }
    let Ok(pinned) = pin(spec, stock) else {
        return Output::Bad;
    };
    if !single || pinned.is_none() {
        return Output::Chain;
    }
    if pinned.is_some_and(|p| p.eq_ignore_ascii_case(expected)) {
        Output::Pinned
    } else {
        Output::Bad
    }
}

pub(in crate::ctl) fn integrity_line(status: Option<&str>, record_md5: &mut dyn FnMut(u128, i32)) -> String {
    let fetched;
    let status = match status {
        Some(s) => s,
        None => {
            fetched = live_status();
            &fetched
        }
    };
    let mut lines = status.lines();
    let header = lines.next().unwrap_or("");
    let (wrapper, safe) = header
        .strip_prefix("wrapper=")
        .and_then(|s| s.split_once(" safe="))
        .filter(|(w, s)| matches!(*w, "0" | "1") && matches!(*s, "0" | "1"))
        .unwrap_or(("unknown", "unknown"));
    let rows = lines.filter_map(|s| s.split_once(' ')).collect::<Vec<_>>();
    let checked_contents = |p: PathBuf| {
        if collect::clean(&p) { contents(&p) } else { String::new() }
    };
    let targets = checked_contents(path(APP).join("dp-manager/livepatch-targets.txt"));
    let catalog = checked_contents(path("/data/nemesis/livepatch/table"));
    let table = catalog
        .lines()
        .filter_map(|row| {
            let mut f = row.split_whitespace();
            let (p, _, s, m) = (f.next()?, f.next()?, f.next()?, f.next()?);
            md5(m).then_some((p, (s, m)))
        })
        .collect();
    let pkg = checked_contents(path("/data/nemesis/livepatch/pkg/danpung/status"));
    let pkg_status = if pkg.is_empty() {
        "unavailable"
    } else if package_ok(&pkg) {
        "ok"
    } else {
        "bad"
    };
    let (mut bad, mut missing) = (
        pkg_status == "bad",
        catalog.is_empty() || pkg_status == "unavailable",
    );
    let (mut total, mut out_ok, mut out_chain, mut sys_bad, mut shared, mut chain) = (0, 0, 0, 0, 0, 0);
    let (mut mt, mut mo, mut ft, mut fo) = (0, 0, 0, 0);
    let (owners, complete) = owners(&targets);
    let mut peers = BTreeSet::new();
    for row in targets
        .lines()
        .map(str::trim)
        .filter(|s| !s.is_empty() && !s.starts_with('#'))
    {
        total += 1;
        let cols = row.split_ascii_whitespace().collect::<Vec<_>>();
        let [expect, target, spec] = cols.as_slice() else {
            bad = true;
            continue;
        };
        if !target.starts_with("/system/")
            || target.contains("..")
            || !matches!(*expect, "mounted" | "farmed")
        {
            bad = true;
            continue;
        }
        let fx = *spec == "featurexml"
            && *target == "/system/onebin/*/featurexml.cfg"
            && *expect == "mounted";
        let actual = rows.iter().find_map(|&(p, s)| (p == *target).then_some(s));
        let live = if fx {
            featurexml(&rows, safe)
        } else {
            actual == Some(*expect) || *expect == "mounted" && actual == Some("farmed")
        };
        if *expect == "mounted" {
            mt += 1;
            mo += i32::from(live);
        } else {
            ft += 1;
            fo += i32::from(live);
        }
        bad |= !live;
        let members: Vec<&str> = if fx {
            rows.iter()
                .filter_map(|&(p, _)| {
                    let model = p
                        .strip_prefix("/system/onebin/")?
                        .strip_suffix("/featurexml.cfg")?;
                    (!model.is_empty() && !model.contains('/') && !matches!(model, "." | ".."))
                        .then_some(p)
                })
                .collect()
        } else {
            vec![target]
        };
        let mut verified = !fx || live;
        let mut chain_verified = verified && !members.is_empty();
        let mut unreadable = false;
        for member in members {
            unreadable |= fs::File::open(path(member)).is_err();
            let single = if let Some(owner) = owners.get(member) {
                if owner.danpung && !owner.peers.is_empty() {
                    shared += 1;
                    peers.extend(owner.peers.iter().copied());
                }
                complete && owner.danpung && !owner.uncertain && owner.peers.is_empty()
            } else {
                true
            };
            match output(member, spec, single, &table, record_md5) {
                Output::Pinned => (),
                Output::Bad => {
                    bad = true;
                    verified = false;
                    chain_verified = false;
                }
                Output::Missing => {
                    missing = true;
                    verified = false;
                    chain_verified = false;
                }
                Output::Chain => {
                    missing = true;
                    verified = false;
                    chain += 1;
                }
            }
        }
        sys_bad += i32::from(unreadable);
        bad |= unreadable;
        out_ok += i32::from(verified);
        out_chain += i32::from(chain_verified);
    }
    let build = build();
    let live = mo + fo;
    let unmounted = mt + ft - live;
    let verdict = if wrapper == "unknown" {
        "unavailable"
    } else if safe == "1" {
        "safe_mode"
    } else if targets.is_empty() {
        "unavailable"
    } else if bad {
        "mismatch"
    } else if missing {
        "unavailable"
    } else if wrapper == "1"
        && total > 0
        && out_ok == total
        && live == total
        && build.starts_with("danpung-")
    {
        "ok"
    } else {
        "mismatch"
    };
    let peers = if peers.is_empty() {
        "none".to_string()
    } else {
        peers.into_iter().collect::<Vec<_>>().join(",")
    };
    format!("status={verdict} wrapper={wrapper} safe={safe} live={live}/{total} out={out_ok}/{total} mounted={mo}/{mt} farmed={fo}/{ft} unmounted={unmounted} sys_bad={sys_bad} pkg_status={pkg_status} build={build} shared={shared} peers={peers} chain_only={chain} out_chain={out_chain}/{total}")
}
pub(in crate::ctl) fn diag_integrity() {
    reply_raw!("{}", history_summary());
    let line = integrity_line(None, &mut |_, _| {});
    replyln!("integrity={line}");
    for field in line.split_whitespace() {
        if let Some(value) = field.strip_prefix("out=") {
            replyln!("out_verified={value}");
        } else if [
            "status=",
            "wrapper=",
            "safe=",
            "mounted=",
            "farmed=",
            "unmounted=",
            "pkg_status=",
            "out_chain=",
            "build=",
        ]
        .iter()
        .any(|s| field.starts_with(s))
        {
            replyln!("{field}");
        }
    }
    replyln!("compat_tier={}\nonebin_model={}", tier(), model());
}

#[cfg(test)]
mod tests {
    use super::*;
    const A: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    const B: &str = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    const C: &str = "cccccccccccccccccccccccccccccccc";

    #[test]
    fn multi_vehicle_pins_require_unique_stock_and_exact_output() {
        assert_eq!(
            pin(&format!("assembly:{A}:{B},{C}:{A}"), C),
            Ok(Some(A.into()))
        );
        assert_eq!(pin(&format!("audio:{C}:{B}"), A), Ok(None));
        assert_eq!(pin(&format!("assembly:{A}:{B},{A}:{C}"), A), Err(()));
        assert_eq!(pin(&format!("assembly:{A}:{B},"), A), Err(()));
        assert_eq!(pin(&format!("assembly:{A}:bad"), A), Err(()));
    }

    #[test]
    fn damaged_package_rows_override_active_status() {
        assert!(package_ok("/system/lib/file.so\tok\tfrom cache\n"));
        assert!(!package_ok(
            "file\tok\tfrom cache\nother\tdamaged\tmissing\n"
        ));
        assert!(!package_ok("file\tpending restart\tfrom cache\n"));
    }
    #[test]
    fn export_only_documented_public_package_ids() {
        for name in ["jmk-autoplay-hud", "korea.projection", "hmgapi.wireless-carplay-aa"] {
            assert_eq!(public_peer(name.as_ref()), name);
        }
        for name in ["jmk-autoplay-hud\n", "owner@example.com", "private-user", "aabbccddeeff"] {
            assert_eq!(public_peer(name.as_ref()), "unknown");
        }
    }
    #[test]
    fn verify_fixture() {
        if std::env::var_os("DANPUNG_INTEGRITY_CASE").is_some() {
            replyln!("integrity={}", integrity_line(None, &mut |_, _| {}));
        }
    }

    #[test]
    fn checks_owned_output_chain_and_dey_header() {
        let root = std::env::temp_dir().join(format!("dp-ctl-integrity-{}", std::process::id()));
        struct Temp(PathBuf);
        impl Drop for Temp {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        fs::create_dir(&root).unwrap();
        let _temp = Temp(root.clone());
        let put = |rel: &str, data: &[u8]| {
            let file = root.join(rel);
            fs::create_dir_all(file.parent().unwrap()).unwrap();
            fs::write(&file, data).unwrap();
            file
        };
        let target = "/system/lib/example.so";
        let pkg = "data/nemesis/livepatch/pkg";
        let md5 = "d41d8cd98f00b204e9800998ecf8427e";
        let helper = put("commands/md5", b"#!/bin/sh\nexec /usr/bin/md5sum \"$1\"\n");
        fs::set_permissions(helper, fs::Permissions::from_mode(0o755)).unwrap();
        let nemesis = put(
            "system/xbin/nemesis",
            format!("#!/bin/sh\necho 'wrapper=1 safe=0'\necho '{target} mounted'\n").as_bytes(),
        );
        fs::set_permissions(nemesis, fs::Permissions::from_mode(0o755)).unwrap();
        put("data/nemesis/apps/danpung/BUILD", b"danpung-test\n");
        let config = "data/nemesis/apps/danpung/dp-manager/livepatch-targets.txt";
        put(
            config,
            format!("mounted {target} assembly:{A}:{md5}\n").as_bytes(),
        );
        put(
            &format!("{pkg}/danpung/status"),
            format!("{target}\tok\tfrom cache\n").as_bytes(),
        );
        put(
            "data/nemesis/livepatch/table",
            format!("{target} ignored {A} {md5}\n").as_bytes(),
        );
        put(target.trim_start_matches('/'), b"");
        let file = put(&format!("data/nemesis/livepatch/out{target}"), b"");
        let inspect = || {
            let output = Command::new(std::env::current_exe().unwrap())
                .args([
                    "--exact",
                    "ctl::livepatch::integrity::tests::verify_fixture",
                    "--nocapture",
                ])
                .env("DANPUNG_ROOT", &root)
                .env("DANPUNG_INTEGRITY_CASE", "1")
                .env("PATH", root.join("commands"))
                .output()
                .unwrap();
            assert!(output.status.success());
            String::from_utf8(output.stdout)
                .unwrap()
                .lines()
                .find_map(|l| l.strip_prefix("integrity="))
                .unwrap()
                .to_string()
        };
        let sole = inspect();
        assert!(sole.starts_with("status=ok "));
        assert!(sole.contains("out=1/1 "));
        assert!(sole.ends_with("out_chain=1/1"));
        // NEMESIS can finish an apps move independently of the LivePatch roots.
        let nemesis = root.join("data/nemesis");
        let storage = nemesis.join("storage");
        fs::create_dir_all(storage.join("livepatch")).unwrap();
        for p in [&nemesis, &storage, &nemesis.join("livepatch"), &storage.join("livepatch")] {
            fs::set_permissions(p, fs::Permissions::from_mode(0o755)).unwrap();
        }
        for rel in ["apps", "livepatch/out", "livepatch/pkg"] {
            let alias = nemesis.join(rel);
            let dst = storage.join(rel);
            fs::rename(&alias, &dst).unwrap();
            fs::set_permissions(&dst, fs::Permissions::from_mode(0o755)).unwrap();
            std::os::unix::fs::symlink(&dst, &alias).unwrap();
            assert_eq!(inspect(), sole, "{rel}");
        }
        let out = nemesis.join("livepatch/out");
        fs::remove_file(&out).unwrap();
        std::os::unix::fs::symlink("../storage/livepatch/out", &out).unwrap();
        assert!(inspect().starts_with("status=mismatch "));
        fs::remove_file(&out).unwrap();
        std::os::unix::fs::symlink(storage.join("livepatch/out"), &out).unwrap();
        put(
            &format!("{pkg}/peer/status"),
            format!("{target}\tapplied\tnext\n").as_bytes(),
        );
        let shared = inspect();
        assert!(shared.starts_with("status=unavailable "));
        assert!(shared.contains("shared=1 peers=unknown chain_only=1"));
        assert!(shared.contains("out=0/1 ") && shared.ends_with("out_chain=1/1"));
        let own_status = root.join(pkg).join("danpung/status");
        let own_rows = fs::read(&own_status).unwrap();
        fs::remove_file(&own_status).unwrap();
        let no_status = inspect();
        assert!(no_status.starts_with("status=unavailable ") && no_status.contains("pkg_status=unavailable "));
        assert!(no_status.contains("out=0/1 ") && no_status.ends_with("out_chain=1/1"));
        fs::write(own_status, own_rows).unwrap();
        fs::write(file, b"tampered").unwrap();
        let bad = inspect();
        assert!(bad.starts_with("status=mismatch "));
        assert!(bad.contains("shared=1 peers=unknown chain_only=0"));
        assert!(bad.ends_with("out_chain=0/1"));
        fs::remove_dir_all(root.join(pkg).join("peer")).unwrap();
        put(config, format!("mounted {target} -\n").as_bytes());
        assert!(inspect().starts_with("status=mismatch "));

        let odex = "/system/app/HKMC_DiPO.odex";
        let apk = "/system/app/HKMC_DiPO.apk";
        let dey = "2a1182cdc4e2086bb078136cb5f0e121";
        put("system/xbin/nemesis", format!("#!/bin/sh\necho 'wrapper=1 safe=0'\necho '{odex} farmed'\necho '{apk} farmed'\n").as_bytes());
        put(config, format!("mounted {odex} -\nfarmed {apk} {md5}\n").as_bytes());
        put("data/nemesis/livepatch/table", format!("{odex} ignored {A} {dey}\n{apk} ignored {A} {md5}\n").as_bytes());
        for (p, bytes) in [(odex, b"dey\n035\0".as_slice()), (apk, b"".as_slice())] {
            put(p.trim_start_matches('/'), bytes);
            put(&format!("data/nemesis/livepatch/out{p}"), bytes);
        }
        let rows = format!("{odex}\tok\tfrom cache\n{apk}\tok\tfrom cache\n");
        put(&format!("{pkg}/danpung/status"), rows.as_bytes());
        put(&format!("{pkg}/jmk-autoplay/status"), format!("{odex}\tpending restart\tok\n").as_bytes());
        assert!(inspect().contains("shared=0 peers=none "));
        put(&format!("{pkg}/jmk-autoplay/status"), rows.as_bytes());
        put(&format!("{pkg}/korea.projection/status"), format!("{odex}\tactive\n{odex}\tapplied\n").as_bytes());
        put(&format!("{pkg}/private-user/status"), rows.as_bytes());
        let managed = inspect();
        assert!(managed.contains("shared=2 peers=jmk-autoplay,korea.projection,unknown "));
        assert!(!managed.contains("private-user"));
    }
}
