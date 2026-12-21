// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::ffi::OsStr;
use std::sync::OnceLock;

pub(super) fn proc_text(file: &str) -> String {
    let mapped = path(file);
    // A fixture may supply boot/uptime; live pid identities always come from procfs.
    fs::read_to_string(&mapped)
        .or_else(|_| fs::read_to_string(file))
        .unwrap_or_default()
}
pub(crate) fn boot() -> String {
    static BOOT: OnceLock<String> = OnceLock::new();
    BOOT.get_or_init(|| {
        let id = proc_text("/proc/sys/kernel/random/boot_id");
        let id = id.trim_end();
        if id.len() == 36 && id.bytes().all(|b| b == b'-' || b.is_ascii_hexdigit()) {
            id.to_owned()
        } else {
            String::new()
        }
    })
    .clone()
}
pub(crate) fn up_raw() -> String {
    proc_text("/proc/uptime")
        .split_whitespace()
        .next()
        .unwrap_or("0")
        .into()
}
pub(super) fn uptime() -> i64 {
    up_raw()
        .split('.')
        .next()
        .and_then(|s| s.parse().ok())
        .unwrap_or(0)
}
pub(super) fn number(s: &str, lo: i64, hi: i64) -> bool {
    s.parse::<i64>()
        .is_ok_and(|v| (lo..=hi).contains(&v) && v.to_string() == s)
}
fn good_model(s: &str) -> bool {
    !matches!(s, "" | "." | ".." | "car_region")
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}
pub(super) fn model() -> String {
    static MODEL: OnceLock<String> = OnceLock::new();
    MODEL
        .get_or_init(|| {
            let mut values = vec![];
            for key in ["ro.mobis.targetdir", "ro.mobis.onebindir"] {
                let value = prop(key);
                if value.is_empty() {
                    continue;
                }
                let v = value.trim_end_matches('/');
                let v = v.strip_prefix("/system/onebin/").unwrap_or(v);
                if !good_model(v) || v.len() > 32 {
                    return "unreadable".into();
                }
                values.push(v.to_owned());
            }
            if !values.is_empty() {
                return if values.iter().all(|v| v == &values[0]) {
                    values.remove(0)
                } else {
                    "ambiguous".into()
                };
            }
            let root = path("/system/onebin");
            if root.is_symlink() {
                return "unreadable".into();
            }
            let mut bad = false;
            for d in entries(&root) {
                if !d.is_dir() || d.is_symlink() || d.file_name() == Some(OsStr::new("car_region"))
                {
                    continue;
                }
                let name = d.file_name().and_then(OsStr::to_str).unwrap_or("");
                if good_model(name) {
                    values.push(name.into())
                } else {
                    bad = true
                }
            }
            match values.len() {
                0 if !bad && (!root.is_dir() || fs::read_dir(&root).is_ok()) => "none".into(),
                0 => "unreadable".into(),
                1 if !bad && values[0].len() <= 32 => values.remove(0),
                _ => "ambiguous".into(),
            }
        })
        .clone()
}
pub(crate) fn tier() -> &'static str {
    let product = prop("ro.build.product");
    let model = model();
    let standard = tier_for(&product, &model, false);
    if standard == "unsupported" && crate::hooks::installed_native() {
        tier_for(&product, &model, true)
    } else {
        standard
    }
}

pub(super) fn tier_for(product: &str, m: &str, native_porter: bool) -> &'static str {
    let Some([head, var, version, sub, date]) = d_common::firmware::domestic(product) else {
        return "unsupported";
    };
    // Only an identified vehicle and the seven-slot Native package can
    // attempt a version outside the original firmware pack range.
    let probe = native_porter && m != "none";
    if !probe && !matches!(version, "V039" | "V040") {
        return "unsupported";
    }
    if m != "none"
        && (m.starts_with('_')
            || !m.ends_with("_kr")
            || m.len() > 32
            || !m
                .bytes()
                .all(|b| b == b'_' || b.is_ascii_lowercase() || b.is_ascii_digit()))
    {
        return "unsupported";
    }
    // EV6 has a V040 baseline only. Keep other generations out of the V039
    // whitelist and never infer cvev_kr from either product name alone.
    if matches!(head, "CVEV" | "ECOKMC") && m == "cvev_kr" {
        return if d_common::projection_vehicle(product.as_bytes(), m.as_bytes(), b"") {
            "verified"
        } else {
            "compat"
        };
    }
    if head == "CVEV" {
        return "unsupported";
    }
    let official = matches!(m, "none" | "neev_kr" | "ax1_kr" | "nx4_kr" | "ceev_kr" | "cvev_kr");
    let native = match head {
        "NEEV" => "neev_kr",
        "AX1" => "ax1_kr",
        "NX4" => "nx4_kr",
        "CEEV" => "ceev_kr",
        _ => "",
    };
    let pool = match head {
        "ECOHMC" => Some(&["neev_kr"][..]),
        "ECOHMCSE" => Some(&["ceev_kr"][..]),
        "HYUNDAI" => Some(&["ax1_kr", "nx4_kr"][..]),
        _ => None,
    };
    if native.is_empty() && pool.is_none() {
        return if official { "unsupported" } else { "compat" };
    }
    // 공식 V040(261103) 허용 쌍. 활성 모델이 명시적으로 일치해야 하며(미지정·ambiguous 거부),
    // 전용 머리의 불일치는 거부하고 공용 머리의 목록 밖 모델은 아래 일반 규칙(compat/거부)을 따른다.
    if version == "V040" && sub == "001" && date == "261103" && matches!(var, "0000" | "S5W_M") {
        // Keep V040 transport, settings and installation on the same exact model matrix.
        if d_common::projection_vehicle(product.as_bytes(), m.as_bytes(), b"") {
            return "verified";
        }
        if !native.is_empty() {
            return "unsupported";
        }
    }
    let verified =
        version == "V039" && sub == "001" && date == "260902" && matches!(var, "0000" | "S5W_M");
    if !verified && !probe && !(version == "V040" || date > "260902" || (date == "260902" && sub > "001")) {
        return "unsupported";
    }
    if !native.is_empty() && (m == "none" || m == native) || pool.is_some_and(|p| p.contains(&m)) {
        if verified {
            "verified"
        } else {
            "compat"
        }
    } else if pool.is_some() && !official {
        "compat"
    } else {
        "unsupported"
    }
}
pub(crate) fn dev_on() -> bool {
    let build = path(APP).join("BUILD");
    let dir = path(CONF);
    if path(APP).is_symlink() || dir.is_symlink() {
        return false;
    }
    let b = first(&build);
    let token = b.split(' ').next().unwrap_or("");
    !token.is_empty() && first(&dir.join("dev.mode")) == format!("v=1 build={token}")
}

#[cfg(test)]
mod tests {
    use super::tier_for;

    #[test]
    fn unregistered_generations_require_native_and_an_active_matching_model() {
        for product in [
            "NEEV.KOR.0000.V036.001.251027",
            "NEEV.KOR.S5W_M.V038.002.260602",
            "NEEV.KOR.0000.V039.001.260101",
            "NEEV.KOR.S5W_M.V041.001.270101",
            "NEEV.KOR.0000.V100.001.290101",
        ] {
            assert_eq!(tier_for(product, "neev_kr", true), "compat");
            assert_eq!(tier_for(product, "neev_kr", false), "unsupported");
            for bad in ["", "none", "ambiguous", "unreadable", "nx4_kr", "_kr"] {
                assert_eq!(tier_for(product, bad, true), "unsupported");
            }
        }
        for (product, model) in [
            ("HYUNDAI.KOR.S5W_M.V038.001.260602", "nx4_kr"),
            ("CVEV.KOR.0000.V041.001.270101", "cvev_kr"),
            ("GN7.KOR.0000.V041.001.270101", "gn7_kr"),
        ] {
            assert_eq!(tier_for(product, model, true), "compat");
            assert_eq!(tier_for(product, model, false), "unsupported");
        }
        assert_eq!(tier_for("NEEV.KOR.0000.V040.001.261103", "neev_kr", true), "verified");
        assert_eq!(tier_for("NEEV.USA.0000.V041.001.270101", "neev_kr", true), "unsupported");
    }
}
