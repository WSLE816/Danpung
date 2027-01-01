// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;

// USB 의존성 선언과 관리 앱의 설치 요청은 모두 이 하한을 사용한다.
const NEMESIS_MIN: &str = include_str!("../../../../schema/nemesis-min.txt");

fn version(text: &str) -> Option<(u16, u16, u16)> {
    let parse = |part: &str| {
        if (1..=4).contains(&part.len()) && part.bytes().all(|c| c.is_ascii_digit()) {
            part.parse().ok()
        } else {
            None
        }
    };
    let mut parts = text.split('.');
    let major = parse(parts.next()?)?;
    let minor = parse(parts.next()?)?;
    let patch = parse(parts.next().unwrap_or("0"))?;
    parts.next().is_none().then_some((major, minor, patch))
}

fn version_ok(installed: Option<(u16, u16, u16)>) -> bool {
    installed
        .zip(version(NEMESIS_MIN.trim_end()))
        .is_some_and(|(installed, required)| installed >= required)
}

/// USB 사전 훅과 앱 설치 큐 모두 /system의 실제 실행 파일을 확인한다.
pub(crate) fn nemesis_supported() -> bool {
    version_ok(nemesis_version())
}

pub(crate) fn nemesis_version() -> Option<(u16, u16, u16)> {
    quiet(&path(NEMESIS))
        .arg("version")
        .stdout(Stdio::piped())
        .output()
        .ok()
        .filter(|o| o.status.success())
        .and_then(|o| {
            let text = String::from_utf8_lossy(&o.stdout);
            version(text.trim_end_matches(['\r', '\n']))
        })
}

fn refuse(msg: &str) -> io::Error {
    let _ = quiet(&path("/system/bin/am"))
        .args([
            "broadcast",
            "-a",
            "com.hkmc.intent.action.TOAST",
            "-e",
            "com.hkmc.intent.extra.TOAST_MESSAGE",
            msg,
            "--ez",
            "com.hkmc.intent.extra.TOAST_POPUPSHOWING",
            "true",
        ])
        .status();
    io::Error::other(msg.to_owned())
}

/// NEMESIS selectors and LivePatch targets. A wildcard never spans a slash.
pub(crate) fn glob(pattern: &str, text: &str) -> bool {
    let (p, t) = (pattern.as_bytes(), text.as_bytes());
    let (mut i, mut j, mut star, mut restart) = (0, 0, None, 0);
    while j < t.len() {
        match p.get(i) {
            Some(b'*') => {
                star = Some(i);
                restart = j;
                i += 1;
            }
            Some(c) if *c == t[j] || *c == b'?' && t[j] != b'/' => {
                i += 1;
                j += 1;
            }
            _ => {
                if let Some(s) = star {
                    if t[restart] == b'/' {
                        return false;
                    }
                    restart += 1;
                    j = restart;
                    i = s + 1;
                } else {
                    return false;
                }
            }
        }
    }
    p[i..].iter().all(|c| *c == b'*')
}
fn selectors(meta: &str) -> Option<(&str, &str)> {
    let (mut in_section, mut found, mut os, mut models, mut id) = (false, false, None, None, None);
    for raw in meta.lines() {
        let line = raw.trim();
        if line.starts_with('[') {
            in_section = line == "[nemesis]";
            if in_section && found {
                return None;
            }
            found |= in_section;
        } else if in_section {
            let Some((k, v)) = line.split_once('=') else {
                continue;
            };
            let slot = match k.trim() {
                "id" => &mut id,
                "os" => &mut os,
                "models" => &mut models,
                _ => continue,
            };
            if slot.replace(v.trim()).is_some() {
                return None;
            }
        }
    }
    if id != Some("danpung") {
        return None;
    }
    Some((os?, models?))
}
fn valid_models(list: &str) -> bool {
    !list.is_empty()
        && list.len() <= 255
        && list.split(',').all(|s| {
            s == "*_kr"
                || (s.len() > 3
                    && s.len() <= 32
                    && !s.starts_with('_')
                    && s.ends_with("_kr")
                    && s.bytes()
                        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_'))
        })
}
fn admits(
    product: &str,
    model: &str,
    tier: &str,
    os: &str,
    models: &str,
    restriction: Option<&str>,
) -> bool {
    if !matches!(tier, "verified" | "compat")
        || !valid_models(models)
        || restriction.is_some_and(|s| !valid_models(s))
        || os.is_empty()
        || os.len() > 2048
        || !os.split(',').all(|s| {
            !s.is_empty()
                && s.bytes()
                    .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit() || b"._*?".contains(&b))
        })
        || !os.split(',').any(|s| glob(s, product))
    {
        return false;
    }
    let head = product.split('.').next().unwrap_or("");
    // An unregistered Kia on a shared image may still use Universal. Neither
    // a missing EV6 model nor another generation can qualify for Fast.
    if matches!(head, "CVEV" | "ECOKMC") {
        if head == "CVEV" && model != "cvev_kr" {
            return false;
        }
        if !models.split(',').any(|s| s == "*_kr") && (model != "cvev_kr" || tier != "verified") {
            return false;
        }
    }
    let direct = match head {
        "NEEV" => "neev_kr",
        "AX1" => "ax1_kr",
        "NX4" => "nx4_kr",
        "CEEV" => "ceev_kr",
        _ => "",
    };
    if matches!(head, "ECOHMC" | "ECOHMCSE" | "HYUNDAI")
        && !models.split(',').any(|allowed| allowed == model)
    {
        return false;
    }
    let active = match (head, model) {
        ("ECOHMC", "neev_kr") | ("ECOHMCSE", "ceev_kr") | ("HYUNDAI", "ax1_kr" | "nx4_kr") => model,
        ("ECOHMC" | "ECOHMCSE" | "HYUNDAI", _) => return false,
        (_, "none")
            if !direct.is_empty()
                && models.contains(',')
                && restriction.is_none_or(|r| r.contains(',')) =>
        {
            direct
        }
        (_, m) if !direct.is_empty() && m != direct => return false,
        (_, "none" | "unreadable" | "ambiguous" | "") => return false,
        (_, m) => m,
    };
    [Some(models), restriction]
        .into_iter()
        .flatten()
        .all(|set| set.split(',').any(|s| glob(s, active)))
}
fn vehicle(pkg: &Path, product: &str) -> Option<(porter::Layout, bool)> {
    let restriction = match std::env::var("DANPUNG_ALLOWED_MODELS") {
        Ok(v) => Some(v),
        Err(std::env::VarError::NotPresent) => None,
        Err(std::env::VarError::NotUnicode(_)) => return None,
    };
    let data = read_text(&pkg.join("NEMESIS.data"), 65536).ok()?;
    let (os, models) = selectors(&data)?;
    let layout = porter::layout(&data, models);
    let (model, tier) = crate::ctl::install_vehicle(product, layout == porter::Layout::Native);
    admits(product, &model, tier, os, models, restriction.as_deref())
        .then_some((layout, crate::ctl::ev::vehicle(product, &model)))
}
pub(super) const SYMBOLS: &[&[u8]] = &[
    b"updateTBTInfo",
    b"updateTBTSubInfo",
    b"updateTBTSubInfo2C",
    b"updateTBTTrapInfo",
    b"updateTPTurnList",
    b"updateTPTurnListNew",
    b"updateTPCrossroadName",
    b"updateTPFlexibleDestinationName",
    b"updateLaneInfo",
    b"updateOperationStatus",
    b"responseNaviAliveStatus",
];
// Keep the original substring contract (including overlapping names) within
// one framework file. Retain just enough suffix for a split symbol.
fn cluster_symbols(mut reader: impl Read) -> io::Result<bool> {
    const CHUNK: usize = 32 * 1024;
    let overlap = SYMBOLS.iter().map(|s| s.len()).max().unwrap_or(1) - 1;
    let mut buf = vec![0u8; CHUNK + overlap];
    let mut kept = 0;
    let mut seen = [false; SYMBOLS.len()];
    let mut remaining = seen.len();
    loop {
        let n = match reader.read(&mut buf[kept..]) {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            result => result?,
        };
        if n == 0 {
            return Ok(remaining == 0);
        }
        if remaining == 0 {
            // Read through EOF so a late I/O failure still rejects this file.
            continue;
        }
        let data = &buf[..kept + n];
        for (i, &first) in data.iter().enumerate() {
            if first != b'u' && first != b'r' {
                continue;
            }
            let candidate = &data[i..];
            if !candidate.starts_with(b"update") && !candidate.starts_with(b"response") {
                continue;
            }
            for (symbol, found) in SYMBOLS.iter().zip(&mut seen) {
                if !*found && candidate.starts_with(symbol) {
                    *found = true;
                    remaining -= 1;
                }
            }
            if remaining == 0 {
                break;
            }
        }
        let end = data.len();
        kept = end.min(overlap);
        buf.copy_within(end - kept..end, 0);
    }
}

fn cluster_ok() -> bool {
    [
        "/system/framework/automotive.odex",
        "/system/framework/automotive.jar",
    ]
    .iter()
    .any(|p| File::open(path(p)).and_then(cluster_symbols).unwrap_or(false))
}
fn audit(exe: &Path, role: &str, file: &Path) -> i32 {
    quiet(exe)
        .arg("audit-audio")
        .arg(role)
        .arg(file)
        .status()
        .ok()
        .and_then(|s| s.code())
        .filter(|n| matches!(n, 0 | 20..=23))
        .unwrap_or(25)
}
fn provider(exe: &Path, role: &str, name: &str) -> i32 {
    for d in ["/vendor/lib", "/system/lib"] {
        let file = path(d).join(name);
        if exists(&file) {
            return audit(exe, role, &file);
        }
    }
    24
}
fn utils(exe: &Path, pkg: &Path) -> i32 {
    let helper = pkg.join("files/native-porter/carplay-utils-converter/libev6aac.so");
    let installed = exists(&path("/system/lib/libev6aac.so"));
    if !exists(&helper) {
        let rc = provider(exe, "utils", "libCarPlayUtils.so");
        return if rc == 0 && installed { 23 } else { rc };
    }
    if !regular(&helper) {
        return 23;
    }
    let rc = audit(exe, "ev6-helper", &helper);
    if rc != 0 {
        return rc;
    }
    if ["libCarPlayUtils.so", "libev6aac.so"]
        .iter()
        .any(|n| exists(&path("/vendor/lib").join(n)))
    {
        return 23;
    }
    if installed {
        let managed = read_text(&path("/data/nemesis/livepatch/pkg/danpung/status"), 65536)
            .is_ok_and(|s| {
                s.lines().any(|line| {
                    let mut f = line.split('\t');
                    f.next() == Some("/system/lib/libev6aac.so") && f.next() == Some("ok")
                })
            });
        // 현재 패키지의 어댑터를 이미 검사한 뒤, 관리 중인 이전 단풍 사본만 교체한다.
        let existing = path("/system/lib/libev6aac.so");
        if !managed
            || (audit(exe, "ev6-helper", &existing) != 0
                && audit(exe, "ev6-previous", &existing) != 0)
        {
            return 23;
        }
    }
    if provider(exe, "utils-ev6-stub", "libCarPlayUtils.so") != 0
        && (!installed || provider(exe, "utils-ev6-forwarded", "libCarPlayUtils.so") != 0)
    {
        return 23;
    }
    if provider(exe, "fdk-soft", "libstagefright_soft_aacdec.so") == 0 {
        0
    } else {
        provider(exe, "fdk-bt", "libbt-codec_aac_dec.so")
    }
}
// NEMESIS invokes pre before copying the stage. Rollback may invoke it
// again on an already filtered package. Never follow a link or delete a
// common binder. An absent optional module stays disabled at runtime.
fn select_ev_module(pkg: &Path, electric: bool) -> io::Result<()> {
    let manager = match Dir::open(&pkg.join("dp-manager")) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        result => result?,
    };
    let jar = manager.child(crate::ctl::ev::JAR);
    match fs::symlink_metadata(&jar) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
        Ok(m) if !m.is_file() || m.nlink() != 1 || m.len() == 0 => Err(invalid()),
        Ok(_) if electric => Ok(()),
        Ok(_) => unlink(&jar),
    }
}

pub(super) fn run() -> io::Result<()> {
    if !nemesis_supported() {
        return Err(refuse(&format!(
            "단풍 설치에는 NEMESIS {} 이상이 필요합니다. NEMESIS를 업데이트하고 재부팅하세요.",
            NEMESIS_MIN.trim_end()
        )));
    }
    let status = nemesis_status().unwrap_or_default();
    let header = status.lines().next().unwrap_or("");
    if !header.split_ascii_whitespace().any(|s| s == "wrapper=1") {
        return Err(refuse(
            "단풍 LivePatch 래퍼가 활성화되지 않았습니다. 헤드유닛을 재부팅해주세요.",
        ));
    }
    if header.split_ascii_whitespace().any(|s| s == "safe=1") {
        replyln!("단풍 설치 시점에 안전 모드가 켜져 있습니다.");
    }
    let pkg = std::env::current_dir()?;
    // Use the same firmware value for admission and selection, even across the audio audit.
    let product = prop::get("ro.build.product").unwrap_or_default();
    let Some((layout, electric)) = vehicle(&pkg, &product) else {
        return Err(refuse("펌웨어 버전을 확인해주세요"));
    };
    if !cluster_ok() {
        return Err(refuse(
            "단풍 계기판 연동 API 11개 심볼을 확인하지 못했습니다.",
        ));
    }
    let tool = pkg.join("bin/lp-danpung");
    let (utils, opus) = if Dir::open(&pkg.join("bin")).is_ok()
        && regular(&tool)
        && fs::set_permissions(&tool, fs::Permissions::from_mode(0o755)).is_ok()
    {
        (utils(&tool, &pkg), provider(&tool, "opus", "libopus.so"))
    } else {
        (25, 25)
    };
    Dir::ensure(&path(NATIVE), 0o700)?.atomic(
        "install",
        format!("v1 {utils} {opus}\n").as_bytes(),
        0o600,
    )?;
    if (utils, opus) != (0, 0) {
        return Err(refuse(&format!(
            "단풍 CarPlay 오디오 공급자 검사 실패 (Utils={utils}, Opus={opus})"
        )));
    }
    let backups = path("/data/nemesis/backup");
    for name in [
        "wireless.projection",
        "projection.tbt",
        "wireless.carplay.bt",
        "carplay.wifi.audio",
        "projection.menu",
    ] {
        if exists(&backups.join(name)) {
            return Err(refuse(&format!(
                "구형 패키지 {name}의 백업이 남아 있습니다. 순정 복구 후 설치해주세요."
            )));
        }
    }
    porter::activate(&pkg, &product, layout).inspect_err(|_| {
        let _ = refuse("단풍 앱 지문 팩을 확인할 수 없어 설치를 중단했습니다.");
    })?;
    select_ev_module(&pkg, electric).inspect_err(|_| {
        let _ = refuse("전기차 모듈의 설치 대상을 확인하지 못했습니다.");
    })?;
    dalvik_clean(true, false, false);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn optional_ev_jar_is_filtered_without_touching_the_common_binder() {
        use std::os::unix::fs::symlink;
        let stage = std::env::temp_dir().join(format!("dp-module-test-{}", std::process::id()));
        fs::create_dir(&stage).unwrap();
        let manager = stage.join("dp-manager");
        fs::create_dir(&manager).unwrap();
        let common = manager.join("DClimateBinder.jar");
        let ev = manager.join(crate::ctl::ev::JAR);
        fs::write(&common, b"hvac").unwrap();
        fs::write(&ev, b"ev").unwrap();
        select_ev_module(&stage, true).unwrap();
        assert_eq!(fs::read(&ev).unwrap(), b"ev");
        select_ev_module(&stage, false).unwrap();
        select_ev_module(&stage, false).unwrap();
        assert!(!ev.exists());
        symlink(&common, &ev).unwrap();
        for electric in [true, false] {
            assert!(select_ev_module(&stage, electric).is_err());
        }
        assert_eq!(fs::read(&common).unwrap(), b"hvac");
        fs::remove_file(&ev).unwrap();
        fs::remove_file(&common).unwrap();
        fs::remove_dir(&manager).unwrap();
        fs::remove_dir(&stage).unwrap();
    }

    #[test]
    fn cluster_scan_matches_full_read_across_boundaries_and_short_reads() {
        let all = SYMBOLS.join(&0u8);
        let old = |data: &[u8]| SYMBOLS.iter().all(|s| data.windows(s.len()).any(|w| w == *s));
        for cut in 0..=all.len() {
            let split = all[..cut].chain(&all[cut..]);
            assert!(cluster_symbols(split).unwrap());
            assert_eq!(cluster_symbols(&all[..cut]).unwrap(), old(&all[..cut]));
        }
        for omit in 0..SYMBOLS.len() {
            let mut parts = SYMBOLS.to_vec();
            parts.remove(omit);
            let data = parts.join(&0u8);
            assert_eq!(cluster_symbols(data.as_slice()).unwrap(), old(&data));
        }
        let mut data = vec![0; 32765];
        data.extend_from_slice(&all);
        assert!(cluster_symbols(data.as_slice()).unwrap());
        assert!(!cluster_symbols(&b""[..]).unwrap());
        struct Broken;
        impl Read for Broken {
            fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
                Err(io::ErrorKind::InvalidData.into())
            }
        }
        assert!(cluster_symbols(all.as_slice().chain(Broken)).is_err());
    }
    #[test]
    fn firmware_must_match_both_the_profile_and_active_model() {
        let models = "neev_kr,ax1_kr,nx4_kr,ceev_kr,*_kr";
        let os = "*.KOR.*.V039.*,*.KOR.*.V040.*";
        let shared = "HYUNDAI.KOR.S5W_M.V039.001.260902";
        assert!(admits(
            shared,
            "ax1_kr",
            "verified",
            os,
            "neev_kr,ax1_kr",
            None
        ));
        assert!(!admits(
            shared,
            "nx4_kr",
            "verified",
            os,
            "neev_kr,ax1_kr",
            Some("nx4_kr")
        ));
        assert!(!admits(
            shared,
            "nx4_kr",
            "verified",
            os,
            "neev_kr,ax1_kr,*_kr",
            None
        ));
        assert!(admits(shared, "nx4_kr", "verified", os, models, None));
        for (head, good, bad) in [
            ("HYUNDAI", "ax1_kr", "ceev_kr"),
            ("HYUNDAI", "nx4_kr", "neev_kr"),
            ("ECOHMC", "neev_kr", "nx4_kr"),
            ("ECOHMCSE", "ceev_kr", "ax1_kr"),
        ] {
            let p = format!("{head}.KOR.0000.V039.001.260902");
            assert!(admits(&p, good, "verified", os, models, Some(good)));
            for m in [bad, "unknown_kr", "ambiguous", "none"] {
                assert!(!admits(&p, m, "compat", os, models, None));
            }
            assert!(!admits(&p, good, "verified", os, models, Some(bad)));
            assert!(!admits(&p, good, "verified", "NEEV.KOR.*", models, None));
        }
        let p = "NEEV.KOR.0000.V039.001.260902";
        assert!(admits(p, "none", "verified", os, models, None));
        assert!(!admits(p, "none", "verified", os, "neev_kr", None));
        assert!(!admits(p, "neev_kr", "unsupported", os, models, None));
    }

    #[test]
    fn ev6_needs_its_active_model_and_fast_requires_the_registered_build() {
        let os = "*.KOR.*.V039.*,*.KOR.*.V040.*";
        let fast = "neev_kr,cvev_kr";
        let universal = "neev_kr,cvev_kr,*_kr";
        for head in ["CVEV", "ECOKMC"] {
            for var in ["0000", "S5W_M"] {
                let p = format!("{head}.KOR.{var}.V040.001.261103");
                for models in [fast, universal] {
                    assert!(admits(&p, "cvev_kr", "verified", os, models, None));
                    assert!(!admits(&p, "cvev_kr", "verified", os, models, Some("neev_kr")));
                    for bad in ["none", "ambiguous", "unreadable", "neev_kr"] {
                        assert!(!admits(&p, bad, "unsupported", os, models, None));
                    }
                }
                let other = format!("{head}.KOR.{var}.V039.001.260902");
                assert!(!admits(&other, "cvev_kr", "compat", os, fast, None));
                assert!(admits(&other, "cvev_kr", "compat", os, universal, None));
                assert!(!admits(&p, "other_kr", "compat", os, "other_kr,cvev_kr", None));
                assert_eq!(admits(&p, "other_kr", "compat", os, universal, None), head == "ECOKMC");
            }
        }
    }
    #[test]
    fn descriptor_and_version() {
        let hdr = "[nemesis]\nid=danpung\nos=A,B\nmodels=x_kr\n[service.0]\nmodels=invalid";
        assert_eq!(selectors(hdr), Some(("A,B", "x_kr")));
        assert!(selectors(&format!("{hdr}\n[nemesis]")).is_none());
        assert!(glob("/system/lib/*.so", "/system/lib/abc.so"));
        assert!(!glob("/system/*.so", "/system/lib/abc.so"));
        assert!(!glob("/system?lib/*.so", "/system/lib/abc.so"));
        assert_eq!(NEMESIS_MIN.trim_end(), "1.17.4");
        for rejected in [
            "1.17", "1.17.1", "1.17.2", "1.17.3", "1.17.invalid", "1.17.4-beta", "1.17.4.0",
            "1.18.", "2", "1.17.10000", "1.18.0\n1.17.2", "unknown", "",
        ] {
            assert!(!version_ok(version(rejected)), "{rejected}");
        }
        for newer in ["1.17.4", "1.17.10", "1.18", "1.18.0", "2.0.0"] {
            assert!(version_ok(version(newer)), "{newer}");
        }
    }

    #[test]
    fn fixture_pre() {
        if let Ok(expected) = std::env::var("DANPUNG_FIXTURE_PRE") {
            assert_eq!(run().is_ok(), expected == "ok");
        }
    }
    #[test]
    fn fixture_tier() {
        if let Ok(expected) = std::env::var("DANPUNG_FIXTURE_TIER") {
            assert_eq!(crate::ctl::tier(), expected);
        }
    }
    #[test]
    fn official_v040_pairs_are_verified_and_model_strict() {
        let root = std::env::temp_dir().join(format!("dp-tier-v040-{}", std::process::id()));
        fs::create_dir_all(root.join("props")).unwrap();
        struct Temp(PathBuf);
        impl Drop for Temp {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        let _temp = Temp(root.clone());
        let v040 = |head: &str, var: &str| format!("{head}.KOR.{var}.V040.001.261103");
        let mut cases = vec![];
        for var in ["0000", "S5W_M"] {
            for (head, good, bad) in [
                ("NEEV", "neev_kr", "ax1_kr"),
                ("ECOHMC", "neev_kr", "nx4_kr"),
                ("AX1", "ax1_kr", "nx4_kr"),
                ("NX4", "nx4_kr", "ax1_kr"),
                ("CVEV", "cvev_kr", "neev_kr"),
                ("ECOKMC", "cvev_kr", "ceev_kr"),
                ("CEEV", "ceev_kr", "cvev_kr"),
                ("ECOHMCSE", "ceev_kr", "neev_kr"),
            ] {
                cases.push((v040(head, var), good, "verified"));
                cases.push((v040(head, var), bad, "unsupported"));
                cases.push((v040(head, var), "", "unsupported"));
            }
            for model in ["ax1_kr", "nx4_kr"] {
                cases.push((v040("HYUNDAI", var), model, "verified"));
            }
            for model in ["", "neev_kr", "ceev_kr"] {
                cases.push((v040("HYUNDAI", var), model, "unsupported"));
            }
            // 목록 밖 국내 모델의 공용 머리와 미등록 펌웨어는 기존 호환 규칙을 따른다.
            cases.push((v040("HYUNDAI", var), "cn7_kr", "compat"));
            cases.push((v040("ECOHMCSE", var), "sv_kr", "compat"));
            cases.push((format!("CEEV.KOR.{var}.V040.002.261103"), "ceev_kr", "compat"));
            cases.push((v040("ECOKMC", var), "other_kr", "compat"));
            cases.push((v040("CVEV", var), "other_kr", "unsupported"));
            cases.push((v040("OTHER", var), "cvev_kr", "unsupported"));
            for head in ["CVEV", "ECOKMC"] {
                for suffix in ["V039.001.260902", "V040.001.261104", "V040.002.261103"] {
                    cases.push((format!("{head}.KOR.{var}.{suffix}"), "cvev_kr", "compat"));
                }
            }
        }
        // 날짜·하위 번호가 다른 V040과 V039 기준은 바뀌지 않는다.
        cases.push(("NX4.KOR.0000.V040.001.270101".into(), "nx4_kr", "compat"));
        cases.push(("NEEV.KOR.S5W_M.V040.001.270101".into(), "nx4_kr", "unsupported"));
        cases.push(("NX4.KOR.0000.V039.001.260902".into(), "", "verified"));
        cases.push(("HYUNDAI.KOR.0000.V039.001.260902".into(), "", "unsupported"));
        for (product, model, expected) in cases {
            fs::write(root.join("props/ro.build.product"), &product).unwrap();
            fs::write(root.join("props/ro.mobis.targetdir"), model).unwrap();
            let ok = Command::new(std::env::current_exe().unwrap())
                .args(["--exact", "hooks::pre::tests::fixture_tier", "--nocapture"])
                .env("DANPUNG_FIXTURE_TIER", expected)
                .env("DANPUNG_ROOT", &root)
                .env("DANPUNG_PROP_MOCK_DIR", root.join("props"))
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null())
                .status()
                .unwrap()
                .success();
            assert!(ok, "{product} model={model:?} -> {expected}");
        }
    }
    #[test]
    fn staged_descriptor_is_mandatory_and_audio_qualification_is_recorded() {
        let root = std::env::temp_dir().join(format!("dp-hook-pre-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        struct Temp(PathBuf);
        impl Drop for Temp {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        let _temp = Temp(root.clone());
        let ram = |s: &str| root.join(s.trim_start_matches('/'));
        let pkg = ram("stage");
        for p in [
            "stage/bin",
            "system/xbin",
            "system/lib",
            "system/framework",
            "data/nemesis",
            "props",
        ] {
            fs::create_dir_all(ram(p)).unwrap();
        }
        let exe = |file: PathBuf, source: &[u8]| {
            fs::write(&file, source).unwrap();
            fs::set_permissions(file, fs::Permissions::from_mode(0o755)).unwrap();
        };
        exe(ram("/system/xbin/nemesis"),b"#!/bin/sh\ncase \"$1\" in version) echo 1.17.4;; livepatch) echo 'wrapper=1 safe=0';; *) exit 1;; esac\n");
        exe(
            pkg.join("bin/lp-danpung"),
            b"#!/bin/sh\n[ \"$1\" = audit-audio ] && [ -f \"$3\" ]\n",
        );
        fs::write(ram("system/framework/automotive.odex"), SYMBOLS.join(&0u8)).unwrap();
        for name in ["libCarPlayUtils.so", "libopus.so"] {
            fs::write(ram("/system/lib").join(name), []).unwrap();
        }
        let product = "HYUNDAI.KOR.S5W_M.V039.001.260902";
        fs::write(ram("props/ro.build.product"), product).unwrap();
        fs::write(ram("props/ro.mobis.targetdir"), "/system/onebin/nx4_kr").unwrap();
        let run_pre = |expected: &str, allowed: &str| {
            assert!(Command::new(std::env::current_exe().unwrap())
                .args(["--exact", "hooks::pre::tests::fixture_pre", "--nocapture"])
                .current_dir(&pkg)
                .env("DANPUNG_FIXTURE_PRE", expected)
                .env("DANPUNG_ROOT", &root)
                .env("DANPUNG_PROP_MOCK_DIR", ram("/props"))
                .env("DANPUNG_ALLOWED_MODELS", allowed)
                .status()
                .unwrap()
                .success());
        };
        run_pre("bad", "nx4_kr");
        let descriptor = pkg.join("NEMESIS.data");
        let write_models = |models: &str| {
            fs::write(
                &descriptor,
                format!("[nemesis]\nid=danpung\nos={product}\nmodels={models}\n"),
            )
            .unwrap()
        };
        write_models("neev_kr,ax1_kr");
        run_pre("bad", "nx4_kr");
        let receipt = ram("/data/nemesis/danpung-native/install");
        assert!(!receipt.exists());
        let os = [
            "NEEV.KOR.0000.V039.001.260902",
            "ECOHMC.KOR.S5W_M.V039.001.260902",
            "NEEV.KOR.0000.V040.001.261103",
            "AX1.KOR.S5W_M.V039.001.260902",
            product,
        ];
        fs::write(
            &descriptor,
            format!(
                "[nemesis]\nid=danpung\nos={}\nmodels=neev_kr,ax1_kr\n",
                os.join(",")
            ),
        )
        .unwrap();
        for (firmware, model, expected) in [
            (os[0], "neev_kr", "ok"),
            (os[1], "neev_kr", "ok"),
            (os[2], "neev_kr", "ok"),
            (os[3], "ax1_kr", "ok"),
            (os[4], "ax1_kr", "ok"),
            (os[1], "ax1_kr", "bad"),
            (os[3], "neev_kr", "bad"),
            (os[4], "nx4_kr", "bad"),
            (os[2], "", "bad"),
            (os[4], "", "bad"),
            ("NEEV.KOR.S5W_M.V040.001.261103", "neev_kr", "bad"),
        ] {
            fs::write(ram("props/ro.build.product"), firmware).unwrap();
            fs::write(ram("props/ro.mobis.targetdir"), model).unwrap();
            run_pre(expected, "neev_kr,ax1_kr");
        }
        fs::write(ram("props/ro.build.product"), product).unwrap();
        fs::write(ram("props/ro.mobis.targetdir"), "nx4_kr").unwrap();
        write_models("neev_kr,ax1_kr,nx4_kr,ceev_kr");
        run_pre("ok", "nx4_kr");
        assert_eq!(fs::read_to_string(&receipt).unwrap(), "v1 0 0\n");
        // A universal descriptor still requires both generations if the entire
        // pack tree and index have been lost. A stale active pack is no proof.
        let dex = format!(
            "[nemesis]\nid=danpung\nos={product}\nmodels=nx4_kr,*_kr\n[patch.5]\nengine=dex\npack=files/porter\n"
        );
        fs::write(&descriptor, &dex).unwrap();
        run_pre("bad", "nx4_kr");
        let active = pkg.join("files/porter");
        fs::create_dir_all(&active).unwrap();
        run_pre("bad", "nx4_kr");
        fs::write(&descriptor, dex.replace("nx4_kr,*_kr", "nx4_kr")).unwrap();
        run_pre("bad", "nx4_kr");
        fs::remove_dir(&active).unwrap();
        write_models("neev_kr,ax1_kr,nx4_kr,ceev_kr");
        run_pre("ok", "nx4_kr");
        fs::remove_file(ram("system/lib/libopus.so")).unwrap();
        run_pre("bad", "nx4_kr");
        assert_eq!(fs::read_to_string(&receipt).unwrap(), "v1 0 24\n");
    }
}
