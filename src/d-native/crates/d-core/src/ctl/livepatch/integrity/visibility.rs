// SPDX-License-Identifier: GPL-3.0-or-later
//! Read-only detail for the explicit integrity check and USB export. The
//! collector's filesystem view is not evidence about a running app's mappings.
//! No result here can promote a failed LivePatch check to a successful one.

use super::{collect, path, Output};
use std::{
    fmt::Write as _,
    fs::{File, Metadata},
    io::{self, Read},
    os::unix::fs::MetadataExt,
    time::{Duration, Instant},
};

const MAX_ROWS: u32 = 32;
const BYTE_BUDGET: u64 = 64 * 1024 * 1024;
const TIME_BUDGET: Duration = Duration::from_millis(600);
const BLOCK: usize = 8192;

/// Closed identifiers only. Never echo a model directory, owner ID or path
/// supplied by the live table into a support archive.
fn component(target: &str) -> Option<&'static str> {
    Some(match target {
        "/system/app/HKMC_GPM.odex" => "GPM",
        "/system/app/HKMC_DiPO.odex" => "DiPO",
        "/system/app/HKMC_Navi_ExSL.odex" => "Navi",
        "/system/app/Iap2ServerApp.odex" => "iAP2",
        "/system/app/PhoneProjection.odex" => "PhoneProjection",
        "/system/app/Bluetooth.odex" => "Bluetooth",
        "/system/app/HKMC_BtSettings.odex" => "BtSettings",
        "/system/lib/libautoreceiver_infobank.so" => "AaReceiver",
        "/system/lib/libiap2session.so" => "Iap2Session",
        "/system/lib/libCarPlayCore.so" => "CarPlayCore",
        "/system/lib/libCarPlayAudio.so" => "CarPlayAudio",
        "/system/lib/libCarPlayUtils.so" => "CarPlayUtils",
        "/system/lib/libDCarPlay.so" => "DCarPlay",
        "/system/lib/libDLanes.so" => "DLanes",
        "/system/lib/libDAA.so" => "DAA",
        "/system/lib/libDWireless.so" => "DWireless",
        "/system/etc/permissions/android.hardware.wifi.xml" => "Wifi",
        "/system/etc/permissions/com.hkmc.software.wifihotspot.xml" => "Hotspot",
        "/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml" => {
            "WifiAa"
        }
        "/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml" => "WifiCp",
        "/system/onebin/*/featurexml.cfg" => "FeatureXml",
        _ => {
            let model = target
                .strip_prefix("/system/onebin/")?
                .strip_suffix("/featurexml.cfg")?;
            if model.is_empty()
                || model.len() > 64
                || !model
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b))
            {
                return None;
            }
            "FeatureXml"
        }
    })
}

pub(super) fn identity(m: &Metadata) -> (u64, u64, u64, i64, i64) {
    (m.dev(), m.ino(), m.len(), m.ctime(), m.ctime_nsec())
}

// Scope this verdict to the PhoneProjection role table. A matching layout by
// itself cannot identify an input, certify the vehicle or repair a mount.
fn reader_evidence(baseline: &str, input: &str, code: u32) -> &'static str {
    if !d_common::hub::phone_layout(code) || !matches!(code >> 8, 1 | 4 | 5) {
        return "unknown";
    }
    if input == "unlisted" {
        return "compatible";
    }
    if code >> 8 != 1 {
        // A rebound table cannot have come from a reference input.
        return "unknown";
    }
    let mut matched = false;
    for vehicle in input.split(',') {
        let expected = match vehicle {
            "NEEV.V039" | "AX1.V039" | "NX4.V039" => 39,
            "CEEV.V039" => 139,
            "NEEV.V040" => 40,
            "AX1.V040" | "NX4.V040" | "CEEV.V040" => 140,
            "CVEV.V040" => 240,
            _ => return "unknown",
        };
        if code & 255 != expected {
            return "unknown";
        }
        matched |= vehicle == baseline;
    }
    if matched { "verified" } else { "compatible" }
}

#[derive(Default)]
pub(super) struct Findings {
    lines: String,
    inputs: String,
    pub(super) retained_utils: Option<&'static str>,
    rows: u32,
    read: u64,
    spent: Duration,
    same: u32,
    different: u32,
    unknown: u32,
    truncated: bool,
}

impl Findings {
    // Compare only the stock column of the table already read by inspection.
    // Never print a table value or treat a matching component as a model ID.
    pub(super) fn stock_inputs(&mut self, table: &super::Table<'_>) {
        let (baseline, input) =
            self.reference_inputs(table, &crate::ctl::prop("ro.build.product"), &crate::ctl::model());
        if let Some(code) = crate::hub::phone_layout() {
            let _ = writeln!(self.inputs, "stock_selector={},{}", code & 255, code >> 8);
            let _ = writeln!(self.inputs, "stock_readers={}", reader_evidence(baseline, input, code));
        }
    }

    fn reference_inputs(
        &mut self, table: &super::Table<'_>, product: &str, model: &str,
    ) -> (&'static str, &'static str) {
        use super::{references, Entry};
        let mut matched = references::VEHICLES.iter()
            .filter(|(_, id, names)| *id == model && names.contains(&product));
        let baseline = match (matched.next(), matched.next()) {
            (Some((name, _, _)), None) => *name,
            _ => "unknown",
        };
        let active = format!("/system/onebin/{model}/featurexml.cfg");
        let _ = writeln!(self.inputs, "stock_inputs=livepatch_table_v1\nstock_baseline={baseline}");
        let mut verdicts = String::with_capacity(references::FILES.len());
        let mut phone = "missing";
        for file in references::FILES {
            // Do not select another feature record when several onebin folders exist.
            let entry = if file.field == "stock_feature" {
                if matches!(model, "none" | "ambiguous" | "unreadable" | "" | "*")
                    || component(&active) != Some("FeatureXml")
                {
                    None
                } else {
                    table.get(active.as_str())
                }
            } else {
                table.get(file.target)
            };
            let label = match entry {
                None if file.target == super::UTILS && self.retained_utils.is_some() => file.groups.iter()
                    .find_map(|(key, group)| (Some(*key) == self.retained_utils).then_some(*group))
                    .unwrap_or("unlisted"),
                None => "missing",
                Some(Entry::Ambiguous) => "ambiguous",
                Some(Entry::Pair { stock: input, .. }) if super::md5(input) => file
                    .groups
                    .iter()
                    .find_map(|(key, group)| key.eq_ignore_ascii_case(input).then_some(*group))
                    .unwrap_or("unlisted"),
                _ => "invalid",
            };
            if file.field == "stock_phone_projection" {
                phone = label;
            }
            // 'unlisted' is a complete but different input, unlike a missing record.
            verdicts.push(if baseline == "unknown" || matches!(label, "missing" | "invalid" | "ambiguous") {
                'U'
            } else if label.split(',').any(|name| name == baseline) {
                'M'
            } else {
                'D'
            });
            let _ = writeln!(self.inputs, "{}={label}", file.field);
        }
        let _ = writeln!(self.inputs, "stock_comparison={verdicts}");
        (baseline, phone)
    }

    /// Check regular files only. Identical device and inode avoid all additional
    /// data reads. For copies, check bounded chunks only until the first mismatch.
    pub(super) fn compare(&mut self, target: &str) -> io::Result<&'static str> {
        let started = Instant::now();
        let result = self.compare_open(target);
        self.spent = self.spent.saturating_add(started.elapsed());
        result
    }

    fn compare_open(&mut self, target: &str) -> io::Result<&'static str> {
        let mut current = collect::open_file(&path(target))?;
        let mut built = collect::open_file(
            &path("/data/nemesis/livepatch/out").join(target.trim_start_matches('/')),
        )?;
        let (a, b) = (current.metadata()?, built.metadata()?);
        if a.dev() == b.dev() && a.ino() == b.ino() {
            return Ok("same");
        }
        let result = if a.len() != b.len() {
            "different"
        } else {
            self.compare_copy(&mut current, &mut built, a.len())?
        };
        if identity(&current.metadata()?) != identity(&a)
            || identity(&built.metadata()?) != identity(&b)
        {
            return Ok("unknown");
        }
        Ok(result)
    }

    #[inline(never)]
    fn compare_copy(
        &mut self,
        a: &mut File,
        b: &mut File,
        mut left: u64,
    ) -> io::Result<&'static str> {
        let start = Instant::now();
        let mut buf = [0u8; BLOCK];
        let mut other = [0u8; BLOCK];
        while left > 0 {
            let size = left.min(BLOCK as u64) as usize;
            self.read = self.read.saturating_add((size as u64) * 2);
            if self.read > BYTE_BUDGET || self.spent.saturating_add(start.elapsed()) >= TIME_BUDGET
            {
                return Ok("unknown");
            }
            a.read_exact(&mut buf[..size])?;
            b.read_exact(&mut other[..size])?;
            if buf[..size] != other[..size] {
                return Ok("different");
            }
            left -= size as u64;
        }
        Ok("equal")
    }

    pub(super) fn note(
        &mut self,
        target: &str,
        state: Option<&str>,
        verified: Option<&Output>,
        unreadable: bool,
    ) {
        if self.rows >= MAX_ROWS {
            self.truncated = true;
            return;
        }
        let name = component(target);
        let reported = match state {
            Some("mounted") => "mounted",
            Some("farmed") => "farmed",
            Some("unmounted") => "unmounted",
            None => "absent",
            _ => "unknown",
        };
        let output = match verified {
            Some(Output::Pinned) => "verified",
            Some(Output::Chain) => "chain",
            Some(Output::Bad) => "failed",
            Some(Output::Missing) | None => "unavailable",
        };
        let visible = if unreadable {
            "unreadable"
        } else if name.is_some() && matches!(verified, Some(Output::Pinned)) {
            self.compare(target).unwrap_or("unknown")
        } else {
            "unknown"
        };
        match visible {
            "same" | "equal" => self.same += 1,
            "different" => self.different += 1,
            _ => self.unknown += 1,
        }
        self.rows += 1;
        let _ = writeln!(
            self.lines,
            "integrity_item_{}={},{reported},{output},{visible}",
            self.rows,
            name.unwrap_or("other")
        );
    }

    pub(super) fn text(self) -> String {
        if self.rows == 0 {
            return self.inputs;
        }
        format!("integrity_detail=v1\nintegrity_scope=collector\nintegrity_items={}\nintegrity_equal={}\nintegrity_different={}\nintegrity_unknown={}\nintegrity_truncated={}\n{}{}",
            self.rows, self.same, self.different, self.unknown, u8::from(self.truncated), self.lines, self.inputs)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reader_evidence_is_scoped_to_the_input_and_current_service() {
        let unique = 1 << 8;
        let rebound = 4 << 8;
        let complete = 5 << 8;
        assert_eq!(reader_evidence("unknown", "unlisted", complete | 255), "compatible");
        assert_eq!(reader_evidence("unknown", "unlisted", unique | 255), "unknown");
        assert_eq!(reader_evidence("NEEV.V040", "NEEV.V040", complete | 255), "unknown");
        for (input, layout) in [("AX1.V039,NX4.V039", 39), ("CEEV.V039", 139), ("NEEV.V040", 40),
            ("AX1.V040,NX4.V040", 140), ("CEEV.V040", 140), ("CVEV.V040", 240), ("NEEV.V039", 39)] {
            for model in input.split(',') {
                assert_eq!(reader_evidence(model, input, unique | layout), "verified");
                assert_eq!(reader_evidence(model, input, rebound | layout), "unknown");
                assert_eq!(reader_evidence(model, input, unique | (layout ^ 1)), "unknown");
                assert_eq!(reader_evidence(model, input, 512 | layout), "unknown");
            }
            assert_eq!(reader_evidence("unknown", input, unique | layout), "compatible");
            assert_eq!(reader_evidence("unknown", "unlisted", rebound | layout), "compatible");
            assert_eq!(reader_evidence("unknown", "unlisted", unique | layout), "compatible");
        }
        for input in ["invalid", "ambiguous", "missing", "", "CVEV.V040,NEEV.V039"] {
            assert_eq!(reader_evidence("CVEV.V040", input, unique | 240), "unknown");
        }
        for code in [0, 39, 512 + 39, 768 + 39, 1024 + 255, 1280 + 240, 1280 + 254] {
            assert_eq!(reader_evidence("unknown", "unlisted", code), "unknown");
        }
    }

    #[test]
    fn stock_map_cannot_decide_a_vehicle_from_a_shared_input() {
        use super::super::{references, Entry, Table};
        for (baseline, model, selectors) in references::VEHICLES {
            let active = format!("/system/onebin/{model}/featurexml.cfg");
            let mut rows = Table::new();
            for file in references::FILES {
                let Some((digest, _)) = file.groups.iter()
                    .find(|(_, names)| names.split(',').any(|n| n == *baseline)) else { unreachable!() };
                let target = if file.field == "stock_feature" { &active } else { file.target };
                rows.insert(target, Entry::Pair { stock: digest, expected: "-", bound: true });
            }
            assert_eq!(rows.len(), 13);
            for product in *selectors {
                let mut f = Findings::default();
                f.reference_inputs(&rows, product, model);
                let report = f.text();
                assert!(report.lines().any(|l| l == format!("stock_baseline={baseline}")));
                assert!(report.lines().any(|l| l == format!("stock_comparison={}", "M".repeat(13))));
            }
            for (product, vehicle) in [("CVEV.KOR.0000.V039.001.260902", "cvev_kr"),
                                      ("NEEV.KOR.S5W_M.V040.001.261103", "ambiguous"),
                                      ("NEEV.KOR.0000.V039.001.260902", "nx4_kr")] {
                let mut f = Findings::default();
                f.reference_inputs(&rows, product, vehicle);
                assert!(f.text().contains("stock_baseline=unknown\n"));
            }
            rows.remove("/system/app/HKMC_GPM.odex");
            rows.insert("/system/lib/libautoreceiver_infobank.so", Entry::Pair {
                stock: "00000000000000000000000000000000", expected: "-", bound: false,
            });
            rows.insert("/system/app/PhoneProjection.odex", Entry::Ambiguous);
            let mut f = Findings::default();
            f.reference_inputs(&rows, selectors.first().copied().unwrap_or(""), model);
            assert!(f.text().contains("stock_comparison=DUUM"));
        }
    }

    #[test]
    fn closed_names_only_and_work_is_bounded() {
        for bad in [
            "/system/app/Private.odex",
            "/system/onebin//featurexml.cfg",
            "/system/onebin/../featurexml.cfg",
            "/system/onebin/user@email.test/featurexml.cfg",
            "/system/onebin/x/y/featurexml.cfg",
            "/system/onebin/x\n/featurexml.cfg",
        ] {
            assert_eq!(component(bad), None);
        }
        assert_eq!(
            component("/system/onebin/cvev_kr/featurexml.cfg"),
            Some("FeatureXml")
        );
        let mut f = Findings::default();
        for _ in 0..MAX_ROWS + 1 {
            f.note(
                "/system/app/Private.odex",
                Some("untrusted"),
                Some(&Output::Pinned),
                false,
            );
        }
        let report = f.text();
        assert!(!report.contains("Private") && !report.contains("untrusted"));
        assert!(report.contains("integrity_truncated=1"));
        assert_eq!(report.matches("integrity_item_").count(), MAX_ROWS as usize);
    }

    #[test]
    fn unverified_output_must_not_claim_a_live_match() {
        let mut f = Findings::default();
        for out in [Output::Bad, Output::Missing, Output::Chain] {
            f.note(
                "/system/app/HKMC_GPM.odex",
                Some("unmounted"),
                Some(&out),
                false,
            );
        }
        let report = f.text();
        assert!(report.contains("integrity_unknown=3\n"));
        assert!(report.contains("GPM,unmounted,failed,unknown"));
    }
}
