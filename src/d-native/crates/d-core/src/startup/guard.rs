// SPDX-License-Identifier: GPL-3.0-or-later
//! No package-manager commands: even its list operation rewrites both databases.
use crate::{ctl, hooks, path, prop};
use d_common::contract_generated::settings_txn;
use std::{fs, io, path::Path};

const ROOT: &str = "/data/nemesis";
const CONTROL: &str = "/data/nemesis/danpung-control";
const LIVE: &str = "/data/nemesis/livepatch";

type Check = Result<(), &'static str>;

fn absent(file: &Path) -> bool {
    matches!(fs::symlink_metadata(file), Err(e) if e.kind() == io::ErrorKind::NotFound)
}

fn provider(id: &str) -> Check {
    let lower = id.to_ascii_lowercase();
    match lower.as_str() {
        "local.hkmc.factory82" => Err("factory82"),
        "comfort.gen5w" | "hmgapi-comfort" => Err("comfort"),
        // Includes the standalone mod host. There is no authoritative, public
        // feature-level opt-out on all supported versions. Respect a possible veto.
        _ if [
            "hmgapi",
            "hmg-api",
            "hmg.api",
            "consent",
            "factory82",
            "welcome",
            "comfort",
        ]
        .iter()
        .any(|name| lower.contains(name)) =>
        {
            Err("shared")
        }
        _ => Ok(()),
    }
}

fn registry(rows: &str, services: bool) -> Check {
    let mut ours = false;
    if !rows.ends_with('\n') || rows.contains('\0') {
        return Err("registry");
    }
    for row in rows.lines() {
        let mut fields = row.split('|');
        let id = fields.next().ok_or("registry")?;
        if id.is_empty() || id.trim() != id || fields.count() != if services { 4 } else { 3 } {
            return Err("registry");
        }
        let (owner, name) = if services {
            id.split_once('/').ok_or("registry")?
        } else {
            (id, "")
        };
        if owner.is_empty()
            || owner.contains('/')
            || (services && (name.is_empty() || name.contains('/')))
        {
            return Err("registry");
        }
        provider(owner)?;
        provider(name)?;
        if owner == "danpung" && (!services || name == "dp-native-health") {
            if ours {
                return Err("registry");
            }
            ours = true;
        }
    }
    if ours {
        Ok(())
    } else {
        Err("registry")
    }
}

// The package queue is independent of the app storage migration. Inspect only
// its bounded control records. Never open an installer, an APK or a job log.
fn idle_queue(root: &Path) -> Check {
    let queue = root.join("queue");
    if absent(&queue) {
        return Ok(());
    }
    if !hooks::checked_dir(&queue) || !absent(&queue.join("reboot.req")) {
        return Err("registry");
    }
    let mut entries = fs::read_dir(&queue).map_err(|_| "registry")?;
    for entry in entries.by_ref().take(512) {
        let entry = entry.map_err(|_| "registry")?.path();
        if entry.extension().is_none_or(|ext| ext != "job") {
            continue;
        }
        if !entry.file_stem().is_some_and(|name| {
            name.len() == 8 && name.as_encoded_bytes().iter().all(u8::is_ascii_digit)
        }) {
            return Err("registry");
        }
        let job = hooks::read_text(&entry, 4096).map_err(|_| "registry")?;
        let mut states = job.lines().filter_map(|row| row.strip_prefix("state="));
        if !matches!(states.next(), Some("failed" | "interrupted"))
            || states.next().is_some()
            || !job
                .lines()
                .filter_map(|row| row.strip_prefix("unclean="))
                .eq(["0"])
        {
            return Err("registry");
        }
    }
    if entries.next().is_some() {
        return Err("registry");
    }
    Ok(())
}

fn providers() -> Check {
    let root = path(ROOT);
    idle_queue(&root)?;
    let apps = root.join("apps");
    if !hooks::checked_dir(&apps.join("danpung")) {
        return Err("storage");
    }
    let mut entries = fs::read_dir(&apps).map_err(|_| "registry")?;
    for entry in entries.by_ref().take(512) {
        let name = entry.map_err(|_| "registry")?.file_name();
        provider(name.to_str().ok_or("registry")?)?;
    }
    if entries.next().is_some() {
        return Err("registry");
    }
    for (name, svc) in [("packages.db", false), ("services.db", true)] {
        let text = hooks::read_text(&root.join(name), 256 * 1024).map_err(|_| "registry")?;
        registry(&text, svc)?;
    }
    Ok(())
}

fn boot_ok(raw: &str, id: &str) -> bool {
    let mut words = raw.split_ascii_whitespace();
    id.len() == 36
        && id.bytes().enumerate().all(|(i, c)| {
            if matches!(i, 8 | 13 | 18 | 23) {
                c == b'-'
            } else {
                c.is_ascii_hexdigit()
            }
        })
        && words.next() == Some(id)
        && matches!(words.next(), Some("0" | "1" | "2"))
        && matches!(words.next(), Some("1" | "2" | "3"))
        && words.next().is_none()
}

pub(super) fn ready() -> Check {
    let control = path(CONTROL);
    let live = path(LIVE);
    if !hooks::checked_dir(&control)
        || !hooks::checked_dir(&live)
        || !absent(&live.join("safe"))
        || [
            "D.off",
            "D.off.safemode",
            "DCore.off",
            "DHealth.off",
            settings_txn::STAGED,
            settings_txn::JOURNAL,
        ]
        .iter()
        .any(|f| !absent(&control.join(f)))
    {
        return Err("disabled");
    }
    if !hooks::read_text(&live.join("boot"), 128).is_ok_and(|s| boot_ok(&s, &ctl::boot()))
        || hooks::release_tier() == "unknown"
    {
        return Err("storage");
    }
    let product = prop::get("ro.build.product").map_err(|_| "model")?;
    let (model, _) = ctl::install_vehicle(&product, false);
    if !d_common::projection_vehicle(product.as_bytes(), model.as_bytes(), b"") {
        return Err("model");
    }
    providers()
}

// Match exactly the focused owner/window pair, not a substring from another
// dialog, a historical entry, a title-only spoof, or a hidden surface.
pub(super) fn target(raw: &str) -> bool {
    let mut focus = raw
        .lines()
        .filter_map(|l| l.trim().strip_prefix("mCurrentFocus="));
    let Some(window) = focus.next() else {
        return false;
    };
    if focus.next().is_some()
        || !window
            .strip_prefix("Window{")
            .and_then(|s| s.strip_suffix(" u0 ConsentScreen}"))
            .is_some_and(|id| {
                !id.is_empty() && id.len() <= 8 && id.bytes().all(|c| c.is_ascii_hexdigit())
            })
    {
        return false;
    }
    let mut inside = false;
    let mut seen = false;
    let mut mask = 0u8;
    for line in raw.lines().map(str::trim) {
        if let Some(entry) = line.strip_prefix("Window #") {
            inside = entry.split_once(' ').is_some_and(|(n, name)| {
                n.parse::<u32>().is_ok() && name.strip_suffix(':') == Some(window)
            });
            if inside && seen {
                return false;
            }
            seen |= inside;
        } else if inside {
            for field in line.split_ascii_whitespace() {
                let (bit, expected) = if field.starts_with("package=") {
                    (1, "package=com.android.systemui")
                } else if field.starts_with("ty=") {
                    (2, "ty=2033")
                } else if field.starts_with("mHasSurface=") {
                    (4, "mHasSurface=true")
                } else if field.starts_with("mViewVisibility=") {
                    (8, "mViewVisibility=0x0")
                } else {
                    continue;
                };
                if field != expected {
                    return false;
                }
                mask |= bit;
            }
        }
    }
    seen && mask == 15
}

#[cfg(test)]
mod tests {
    use super::*;

    const WINDOW: &str = "  Window #4 Window{d0ad u0 ConsentScreen}:\n    mOwnerUid=1000 package=com.android.systemui\n    mAttrs=WM.LayoutParams{(0,0)(fillxfill) ty=2033 fl=#a20}\n    mHasSurface=true mViewVisibility=0x0 mDestroying=false\n  Window #5 Window{a4 u0 Dialog}:\n    package=other\n  mCurrentFocus=Window{d0ad u0 ConsentScreen}\n";

    #[test]
    fn requires_a_single_focused_visible_factory_surface() {
        assert!(target(WINDOW));
        for bad in [
            WINDOW.replace("ConsentScreen", "ConsentScreenLocaleDialog"),
            WINDOW.replace("ConsentScreen", "DriverProfile"),
            WINDOW.replace("u0 ", "u1 "),
            WINDOW.replace("2033", "2003"),
            WINDOW.replace("0x0", "0x8"),
            WINDOW.replace("true", "false"),
            WINDOW.replace("android.systemui", "android.other"),
            WINDOW.replace("Focus=Window{d0ad", "Focus=Window{d0ac"),
            WINDOW.replace("Surface=true", "Unknown=true"),
            WINDOW.repeat(2),
            WINDOW.replace("Window #4", "Window #x"),
            WINDOW.replace("mCurrentFocus", "mLastFocus"),
        ] {
            assert!(!target(&bad), "{bad}");
        }
    }

    #[test]
    fn read_only_registries_require_own_records_and_no_conflicting_service() {
        let packages = "danpung|Danpung|0|svc\ncoldstart.heat|Heat|0|svc\n";
        let services = "danpung/dp-native-health|script|dp-manager/native-health.sh|0|auto\n";
        assert_eq!(registry(packages, false), Ok(()));
        assert_eq!(registry(services, true), Ok(()));
        for (id, why) in [
            ("local.hkmc.factory82", "factory82"),
            ("comfort.gen5w", "comfort"),
            ("hmgapi-comfort", "comfort"),
            ("hmg.api", "shared"),
            ("other.consent", "shared"),
        ] {
            assert_eq!(
                registry(&format!("{packages}{id}|Extra|0|svc\n"), false),
                Err(why)
            );
            assert_eq!(
                registry(&format!("{services}{id}/daemon|script|x|0|off\n"), true),
                Err(why)
            );
        }
        for bad in ["", "x|x|0|svc\n", "danpung|x|0\n", packages.trim_end()] {
            assert_eq!(registry(bad, false), Err("registry"));
        }
        assert!(registry(&services.repeat(2), true).is_err());
        assert!(registry("danpung/wrong|script|x|0|boot\n", true).is_err());
    }

    #[test]
    fn cannot_reuse_livepatch_state_from_another_boot() {
        let id = "00000000-0000-0000-0000-000000000001";
        assert!(boot_ok(&format!("{id} 0 1\n"), id));
        for suffix in ["0 0", "1 4", "3 2", "1 2 extra", ""] {
            assert!(!boot_ok(&format!("{id} {suffix}"), id));
        }
        assert!(!boot_ok(&format!("{id} 1 2"), &id.replace('1', "0")));
    }
}
