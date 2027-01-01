// SPDX-License-Identifier: GPL-3.0-or-later
mod references;
mod visibility;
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
// The optional fifth column is the NEMESIS chain key. It is not an
// input fingerprint. Keep legacy four-column rows and never emit the key.
#[derive(Clone, Copy)]
enum Entry<'a> {
    Pair { stock: &'a str, expected: &'a str, bound: bool },
    Ambiguous,
    Invalid,
}
type Table<'a> = BTreeMap<&'a str, Entry<'a>>;

fn read_table(text: &str) -> Table<'_> {
    let mut table = Table::new();
    for row in text.lines() {
        let mut cells = row.split_ascii_whitespace();
        let Some(target) = cells.next() else { continue };
        // NEMESIS must select the file we verify. Never follow a path
        // supplied by this table. Both storage layouts use LP_OUT.
        let parsed = match (cells.next(), cells.next(), cells.next(), cells.next()) {
            (Some(out), Some(stock), Some(output), key)
                if md5(output) && (stock == "-" || md5(stock))
                    && key.is_none_or(|k| k.len() <= 40) && cells.next().is_none() =>
            {
                // The input fingerprint still describes the recorded input.
                // Only a bound row can certify the resulting file.
                let bound = out.strip_prefix("/data/nemesis/livepatch/out") == Some(target);
                Entry::Pair { stock, expected: output, bound }
            }
            _ => Entry::Invalid,
        };
        table.entry(target).and_modify(|v| *v = Entry::Ambiguous).or_insert(parsed);
    }
    table
}

fn applied_state(state: &str) -> bool {
    matches!(state, "ok" | "active" | "applied" | "done" | "patched")
}

// NEMESIS writes target TAB state TAB detail. A detail can describe a
// previous outcome and is never authority for the current lifecycle.
fn package_state(rows: &str) -> &'static str {
    let mut pending = false;
    let mut unknown = false;
    let mut confirmed = false;
    for row in rows.lines().filter(|s| !s.is_empty()) {
        let mut cells = row.splitn(3, '\t');
        let target = cells.next().unwrap_or("");
        match cells.next() {
            Some("failed" | "damaged") => return "bad",
            Some("pending restart") => pending = true,
            Some(s) if !target.is_empty() && applied_state(s) => confirmed = true,
            _ => unknown = true,
        }
    }
    if unknown { "unavailable" } else if pending { "pending" }
    else if confirmed { "ok" } else { "unavailable" }
}

// Package directory names may be locally chosen. Only emit documented public IDs.
// Keep active owners outside this catalog visible as 'unknown', even for valid ASCII names.
fn public_peer(name: &std::ffi::OsStr) -> &'static str {
    const PUBLIC: &[&str] = &[
        "JMK", "jmk", "jmk-autoplay", "jmk-autoplay-hud", "jmk-wifi", "jmk-map-menu",
        "jmk-ambient-sound", "hmgapi", "hmgapi.wireless-carplay-aa", "hmgapi.wireless-carplay-aa-neev-kor",
        "korea.projection", "danpung.manager", "wireless.projection", "enhanced.projection",
        "wireless.carplay.aa", "wireless.cp.aa.neev.kor", "carplay.session", "carplay.ultra.lite",
        "projection.carplay-aa", "projection.turn-by-turn", "projection.wifi-recovery",
        "projection.ev-routing", "projection.carplay-ultra",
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

// NEMESIS 1.17.4 uses up to 128 rows of 1,200 bytes for table,
// and 128 rows of 900 bytes for package status.
const REPORT_LIMIT: usize = 256 * 1024;

// NEMESIS 1.18 no longer writes per-package status. entries records membership,
// not success. Both the live mount and the bound output are checked below.
fn registered(data: &str, id: &std::ffi::OsStr, index: &mut BTreeMap<&str, Owners>) -> bool {
    let Some(name) = id.to_str() else { return false };
    let mut rows = data.lines();
    if rows.next() != Some("[livepatch]")
        || rows.next().and_then(|l| l.strip_prefix("id=")) != Some(name)
        || !data.ends_with('\n')
    {
        return false;
    }
    let mut step = false;
    for row in rows {
        if row.starts_with('[') {
            if step {
                return false;
            }
            if let Some(n) = row.strip_prefix("[file.").or_else(|| row.strip_prefix("[patch.")) {
                let Some(number) = n.strip_suffix(']') else { return false };
                if number.is_empty() || number.len() > 2 || number.starts_with('0')
                    || !number.bytes().all(|c| c.is_ascii_digit())
                {
                    return false;
                }
                step = true;
            }
        } else if let Some(pattern) = row.strip_prefix("target=") {
            if !step || !pattern.starts_with("/system/") || pattern.contains(['[', '\\']) {
                return false;
            }
            step = false;
            if name == "danpung" {
                let Some(owner) = index.get_mut(pattern) else { return false };
                if owner.danpung {
                    return false;
                }
                owner.danpung = true;
            } else {
                // The only wildcard in Danpung is the feature group. Peers
                // matching a tracked path preclude a single-owner claim.
                for (&target, owner) in index.iter_mut() {
                    if crate::hooks::glob(pattern, target) {
                        owner.peers.insert(public_peer(id));
                    }
                }
            }
        }
    }
    !step
}

fn owners(targets: &str, modern: bool) -> (BTreeMap<&str, Owners>, bool) {
    let mut index: BTreeMap<_, _> = target_rows(targets)
        .filter_map(|row| target_fields(row).map(|(_, target, _)| target))
        .filter(|target| modern || tracks_owners(target))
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
        if modern {
            if p.join("removing").symlink_metadata().is_ok()
                || !read_app_record(&p.join("entries"), REPORT_LIMIT)
                    .is_some_and(|s| registered(&s, &dir.file_name(), &mut index))
            {
                complete = false;
            }
            continue;
        }
        let status = p.join("status");
        let Some(data) = read_app_record(&status, REPORT_LIMIT) else {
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
            if f.next().is_some_and(applied_state) {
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

pub(super) const UTILS: &str = "/system/lib/libCarPlayUtils.so";

// NEMESIS 1.18 commits neither an output nor a table row if the entire
// chain leaves the bytes unchanged. This exception is a positive check of
// the specific built-in converter, never a general exemption for a missing row.
fn retained_utils(
    targets: &str, table: &Table<'_>, owners: &BTreeMap<&str, Owners>, complete: bool,
) -> Option<&'static str> {
    if !complete || table.is_empty() || table.contains_key(UTILS)
        || !owners.values().all(|o| o.danpung) || !owners.get(UTILS)?.peers.is_empty()
    {
        return None;
    }
    let mut rows = target_rows(targets).filter_map(target_fields).filter(|&(_, t, _)| t == UTILS);
    let ("mounted", _, spec) = rows.next()? else { return None };
    if rows.next().is_some() || !spec.starts_with("assembly:") {
        return None;
    }
    let output = path("/data/nemesis/livepatch/out/system/lib/libCarPlayUtils.so");
    if !collect::clean(&output)
        || !fs::symlink_metadata(&output).is_err_and(|e| e.kind() == std::io::ErrorKind::NotFound)
    {
        return None;
    }
    let live = path(UTILS);
    let stock = path("/data/nemesis/livepatch/stock/system/lib/libCarPlayUtils.so");
    // libD*.so causes a /system/lib symlink farm. Accept the exact original
    // in that farm or a real file; never use a path read from an entry.
    if !collect::clean(live.parent()?) {
        return None;
    }
    let current = || {
        if live.is_symlink() {
            (fs::read_link(&live).ok()? == stock).then_some(&stock)
        } else {
            Some(&live)
        }
    };
    let source = current()?;
    let mut file = collect::open_file(source).ok()?;
    let before = visibility::identity(&file.metadata().ok()?);
    let size = file.metadata().ok()?.len();
    for &(md5, digest, bytes) in references::UNCHANGED_UTILS {
        if size != bytes || pin(spec, md5).ok()?.as_deref() != Some(md5) {
            continue;
        }
        let (n, actual) = collect::digest_read((&mut file).take(bytes + 1), 8192).ok()?;
        if n == bytes && collect::hex_sha(&actual) == digest && current()? == source
            && visibility::identity(&file.metadata().ok()?) == before
            && visibility::identity(&fs::symlink_metadata(source).ok()?) == before
        {
            return Some(md5);
        }
        break;
    }
    None
}

pub(super) fn quick_retained(targets: &str) -> bool {
    if !crate::hooks::nemesis_version().is_some_and(|v| v >= (1, 18, 0)) {
        return false;
    }
    let Some(text) = collect::safe_text(&path("/data/nemesis/livepatch/table"), REPORT_LIMIT) else {
        return false;
    };
    let (owners, complete) = owners(targets, true);
    retained_utils(targets, &read_table(&text), &owners, complete).is_some()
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
    table: &Table<'_>,
    record_md5: &mut dyn FnMut(u128, i32),
) -> Output {
    let out = path("/data/nemesis/livepatch/out").join(target.trim_start_matches('/'));
    if !collect::clean(&out) || !regular(&out) {
        return Output::Bad;
    }
    let Some(&Entry::Pair { stock, expected, bound: true }) = table.get(target) else {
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
    inspect(status, record_md5, None).line
}

pub(in crate::ctl) fn integrity_report(
    status: Option<&str>,
    record_md5: &mut dyn FnMut(u128, i32),
) -> (String, String) {
    let mut details = visibility::Findings::default();
    let summary = inspect(status, record_md5, Some(&mut details));
    (summary.line, details.text())
}

/// The command result and this read-only result travel together in the
/// detached job's atomic receipt. Never infer success from a child's stdout.
#[derive(Debug, PartialEq, Eq)]
pub(in crate::ctl) struct RepairCheck {
    pub(in crate::ctl) status: &'static str,
    pub(in crate::ctl) live: u32,
    pub(in crate::ctl) total: u32,
}

impl RepairCheck {
    pub(in crate::ctl) fn parse(fields: &[String]) -> Option<Self> {
        let [verdict, live, total] = fields else { return None };
        let count = |s: &str| {
            (s.len() <= 4 && (s == "0" || !s.starts_with('0')) && s.bytes().all(|b| b.is_ascii_digit()))
                .then(|| s.parse::<u32>().ok())
                .flatten()
        };
        let (live, total) = (count(live)?, count(total)?);
        if live > total {
            return None;
        }
        let status = match verdict.as_str() {
            "ok" if live == total && total > 0 => "ok",
            "mismatch" => "mismatch",
            "safe_mode" => "safe_mode",
            "unavailable" => "unavailable",
            _ => return None,
        };
        Some(Self { status, live, total })
    }
}

struct Inspection {
    line: String,
    check: RepairCheck,
    verified: u32,
}

pub(in crate::ctl) fn postcheck() -> RepairCheck {
    let result = inspect(None, &mut |_, _| {}, None);
    let check = result.check;
    let _ = state::bookmark(
        "livepatch_check",
        &format!("v=1 status={} live={}/{} out={}/{}", check.status, check.live, check.total,
                 result.verified, check.total),
    );
    check
}

fn inspect(
    status: Option<&str>,
    record_md5: &mut dyn FnMut(u128, i32),
    mut details: Option<&mut visibility::Findings>,
) -> Inspection {
    let fetched;
    let status = match status {
        Some(s) => s,
        None => {
            fetched = live_status();
            &fetched
        }
    };
    let (wrapper, safe, rows) = reports(status);
    let checked_contents = |p: PathBuf| collect::safe_text(&p, REPORT_LIMIT).unwrap_or_default();
    let targets = patch_targets();
    let catalog = checked_contents(path("/data/nemesis/livepatch/table"));
    let table = read_table(&catalog);
    let version = crate::hooks::nemesis_version();
    let modern = version.is_some_and(|v| v >= (1, 18, 0));
    let (owners, complete) = owners(&targets, modern);
    let retained = if modern && wrapper == "1" && safe == "0" && !rows.contains_key(UTILS) {
        retained_utils(&targets, &table, &owners, complete)
    } else {
        None
    };
    if let Some(report) = details.as_deref_mut() {
        report.retained_utils = retained;
        report.stock_inputs(&table);
    }
    let pkg_status = if modern {
        if complete && !owners.is_empty() && owners.values().all(|owner| owner.danpung) {
            "ok"
        } else {
            "unavailable"
        }
    } else if version.is_none() && path("/data/nemesis/livepatch/pkg/danpung/entries").exists() {
        // An unreadable version cannot establish whether an old status is still authoritative.
        "unavailable"
    } else {
        package_state(&checked_contents(path("/data/nemesis/livepatch/pkg/danpung/status")))
    };
    let mut bad = pkg_status == "bad";
    let mut missing = table.is_empty() || pkg_status != "ok";
    let (mut total, mut out_ok, mut out_chain, mut sys_bad, mut shared, mut chain) = (0, 0, 0, 0, 0, 0);
    let (mut mt, mut mo, mut ft, mut fo) = (0u32, 0u32, 0u32, 0u32);
    let mut peers = BTreeSet::new();
    let mut seen = BTreeSet::new();
    let mut live_bytes = visibility::Findings::default();
    for row in target_rows(&targets) {
        let Some((expect, target, spec)) = target_fields(row) else {
            bad = true;
            continue;
        };
        if !seen.insert(target) {
            bad = true;
            continue;
        }
        if target == UTILS && retained.is_some() {
            continue;
        }
        total += 1;
        let actual = rows.get(target).copied();
        let fx = target == FEATURE_SET;
        let live = if fx {
            wrapper != "unknown" && featurexml(&rows, safe)
        } else {
            actual == Some(expect) || expect == "mounted" && actual == Some("farmed")
        };
        if expect == "mounted" {
            mt += 1;
            mo += u32::from(live);
        } else {
            ft += 1;
            fo += u32::from(live);
        }
        bad |= !live;
        let members: Vec<&str> = if fx {
            rows.keys().copied().filter(|p| feature_member(p)).collect()
        } else {
            vec![target]
        };
        // Keep the public counters compatible with r4, where the logical
        // featurexml group is counted in out only if the group is also live.
        let mut verified = !fx || live;
        let mut chain_verified = verified && !members.is_empty();
        let mut unreadable = false;
        if fx && !live {
            if let Some(log) = details.as_deref_mut() {
                if members.is_empty() || active_feature().is_some_and(|active| !members.contains(&active.as_str())) {
                    log.note(target, None, None, false);
                }
            }
        }
        for member in members {
            let unreadable_now = fs::File::open(path(member)).is_err();
            unreadable |= unreadable_now;
            let single = if let Some(owner) = owners.get(member) {
                if owner.danpung && !owner.peers.is_empty() {
                    shared += 1;
                    peers.extend(owner.peers.iter().copied());
                }
                complete && owner.danpung && !owner.uncertain && owner.peers.is_empty()
            } else {
                true
            };
            let result = output(member, spec, single, &table, record_md5);
            let reported = if fx { rows.get(member).copied() } else { actual };
            let applied = if fx { matches!(reported, Some("mounted" | "farmed")) } else { live };
            // Mount state, verified output and the XML currently visible are distinct.
            let mut mismatch = false;
            if fx && applied && !unreadable_now && matches!(result, Output::Pinned) {
                match live_bytes.compare(member) {
                    Ok("equal" | "same") => (),
                    Ok("different") => { bad = true; mismatch = true; }
                    _ => { missing = true; mismatch = true; }
                }
            }
            if !applied || unreadable_now || mismatch || !matches!(result, Output::Pinned) {
                if let Some(log) = details.as_deref_mut() {
                    log.note(member, reported, Some(&result), unreadable_now);
                }
            }
            match result {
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
        out_ok += u32::from(verified);
        out_chain += i32::from(chain_verified);
    }
    let build = build();
    let live = mo + fo;
    let unmounted = mt + ft - live;
    let verdict = if wrapper == "unknown" {
        "unavailable"
    } else if safe == "1" {
        "safe_mode"
    } else if targets.trim().is_empty() {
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
    let kept = if retained.is_some() { " stock_kept=CarPlayUtils" } else { "" };
    let line = format!("status={verdict} wrapper={wrapper} safe={safe} live={live}/{total} out={out_ok}/{total} mounted={mo}/{mt} farmed={fo}/{ft} unmounted={unmounted} sys_bad={sys_bad} pkg_status={pkg_status} build={build} shared={shared} peers={peers} chain_only={chain}{kept} out_chain={out_chain}/{total}");
    Inspection {
        line,
        check: RepairCheck { status: verdict, live, total },
        verified: out_ok,
    }
}
pub(in crate::ctl) fn diag_integrity() {
    reply_raw!("{}", history_summary());
    let (line, detail) = integrity_report(None, &mut |_, _| {});
    replyln!("integrity={line}");
    reply_raw!("{detail}");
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
            "stock_kept=",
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
    fn repair_receipt_requires_a_complete_bounded_report() {
        let parse = |line: &str| {
            RepairCheck::parse(&line.split_ascii_whitespace().map(String::from).collect::<Vec<_>>())
        };
        for bad in [
            "", "ok", "ok 20", "ok 21 21 extra", "ok 00 00", "ok 0 0",
            "ok 13 21", "ok +21 21", "ok 21 021", "ok 50000 50000",
            "other 13 21", "safe_mode 22 21", "mismatch -1 21",
        ] {
            assert!(parse(bad).is_none(), "{bad}");
        }
        for valid in ["ok 21 21", "mismatch 13 21", "mismatch 21 21", "unavailable 0 0", "safe_mode 0 21"] {
            assert!(parse(valid).is_some(), "{valid}");
        }
    }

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
    fn applied_reports_are_unique_even_for_feature_groups() {
        let p = "/system/onebin/model/featurexml.cfg";
        for (a, b) in [("mounted", "mounted"), ("mounted", "unmounted"), ("unmounted", "farmed")] {
            let raw = format!("wrapper=1 safe=0\n{p} {a}\n{p} {b}\n");
            let (_, _, rows) = reports(&raw);
            assert_eq!(rows.len(), 1);
            assert_eq!(rows.get(p).copied(), Some("ambiguous"));
            assert!(feature_member(p));
            assert!(!feature_member("/system/onebin//featurexml.cfg"));
            assert!(!feature_member("/system/onebin/../featurexml.cfg"));
        }
        assert!(reports("\nwrapper=1 safe=0\n/file mounted").2.is_empty());
    }

    #[test]
    fn damaged_package_rows_override_active_status() {
        assert_eq!(package_state("/system/lib/file.so\tok\tfrom cache\n"), "ok");
        assert_eq!(package_state("file\tok\tfrom cache\nother\tdamaged\tmissing\n"), "bad");
        assert_eq!(package_state("file\tpending restart\tfrom cache\n"), "pending");
        assert_eq!(package_state("file\tinactive\tok\n"), "unavailable");
        assert_eq!(package_state("file\tnot applied\tactive\n"), "unavailable");
        assert_eq!(package_state("file\tok\tcached\nother\tpending restart\tactive\n"), "pending");
        assert_eq!(package_state("file\tpending restart\tactive\nother\tfailed\tok\n"), "bad");
    }
    #[test]
    fn export_only_documented_public_package_ids() {
        for name in ["jmk-autoplay-hud", "korea.projection", "hmgapi.wireless-carplay-aa",
                     "projection.carplay-aa", "projection.turn-by-turn", "projection.wifi-recovery",
                     "projection.ev-routing", "projection.carplay-ultra"] {
            assert_eq!(public_peer(name.as_ref()), name);
        }
        for name in ["jmk-autoplay-hud\n", "owner@example.com", "private-user", "aabbccddeeff", "projection.private"] {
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
            format!("{target} /data/nemesis/livepatch/out{target} {A} {md5}\n").as_bytes(),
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
        put("data/nemesis/livepatch/table", format!("{odex} /data/nemesis/livepatch/out{odex} {A} {dey}\n{apk} /data/nemesis/livepatch/out{apk} {A} {md5}\n").as_bytes());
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
