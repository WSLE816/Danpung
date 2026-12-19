// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use super::super::jobs::capture_value;
use schema::retired;
const LEGACY_USB: &str = "persist.danpung.cp.skip_usb_reset";
const CP_SWITCH: &str = "CarPlay 공조·테마 스위치를 맞추지 못했습니다. 다시 적용해 주세요.";
const CP_THEME: &str = schema::CP_THEME.property;
const SESSION: &str = "/data/nemesis/danpung-log/session";

// 속성 서비스가 연 /data/property 파일도 같은 저널 커밋 경계에 들어간다.
use crate::sys::process::sync_files as sync_system;
fn persisted(p: &str) -> PathBuf {
    std::env::var_os("LL_PROP_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| path("/data/property"))
        .join(p)
}
fn clear_if_present(p: &str) -> io::Result<()> {
    if !exists(&persisted(p)) && prop::get(p).is_ok_and(|v| v.is_empty()) {
        return Ok(());
    }
    prop::clear_persist(p)
}
fn writable() -> Vec<&'static str> {
    let mut keys: Vec<_> = schema::PUBLIC.iter().map(|s| s.property).collect();
    keys.push(schema::CLEANUP_ALIAS);
    keys.extend(
        retired::ALL
            .into_iter()
            .filter(|p| *p != retired::SWITCH_AUTOENTER),
    );
    if !keys.contains(&"persist.danpung.detail.log") {
        keys.push("persist.danpung.detail.log");
    }
    keys
}
const THEME_OFF_CLEANUP: &str = "danpung-theme.ready danpung-theme.ready.tmp danpung-theme.reply danpung-theme.reply.tmp cpc-vs-3.key cpc-vs-3.key.tmp danpung-theme.gate danpung-theme.gate.tmp";
fn clear_private_in(p: &Path, names: &str) -> io::Result<()> {
    if p.is_symlink() || !p.is_dir() {
        return Ok(());
    }
    for name in names.split_ascii_whitespace() {
        let f = p.join(name);
        if f.is_symlink() || regular(&f) {
            unlink(&f)?;
        }
    }
    Ok(())
}
fn private(dir: &str, names: &str) -> io::Result<()> {
    clear_private_in(&path(dir), names)
}
fn gates(name: &str, on: bool) -> io::Result<()> {
    let p = control(name);
    let had = exists(&p);
    if on {
        // Retire the previous role before making a different handshake eligible.
        if !had {
            private(THEME, THEME_OFF_CLEANUP)?;
        }
        return atomic(&p, b"on\n", 0o644);
    }
    unlink(&p)?;
    if had {
        private(THEME, THEME_OFF_CLEANUP)?;
    }
    if name == "cptheme.on" && (had || !control("cpclimate.on").is_file()) {
        private(THEME,"cpc-session.latch cpc-session.latch.tmp cpc-session.infofirst cpc-session.infofirst.tmp")?;
    }
    if !control("cptheme.on").is_file() && !control("cpclimate.on").is_file() {
        private(THEME,"danpung-cpc.ready danpung-cpc.ready.tmp danpung-cpc.caps danpung-cpc.caps.tmp cpc-vs-0.key cpc-vs-0.key.tmp cpc-vs-1.key cpc-vs-1.key.tmp cpc-session.latch cpc-session.latch.tmp cpc-session.infofirst cpc-session.infofirst.tmp")?;
    }
    Ok(())
}
fn clear_guards() -> io::Result<()> {
    let mut ok = true;
    for (p, always) in [
        ("sys.danpung.cc.guard", true),
        ("sys.danpung.cc.pause", true),
        ("sys.danpung.aaclimate", false),
    ] {
        match prop::get(p) {
            Ok(v)
                if !v.is_empty()
                    && (always || v == "paused" || v.starts_with("v1;3;") || v.starts_with("v2;4;")) =>
            {
                ok &= prop::set(p, "").is_ok()
            }
            Err(_) => ok = false,
            _ => (),
        }
    }
    for (dir, names) in [
        (SINK, "danpung-cc-guard danpung-cc-guard.new"),
        (THEME, "danpung-aa-climate.guard"),
    ] {
        let p = path(dir);
        if p.ancestors().any(Path::is_symlink) || (exists(&p) && !p.is_dir()) {
            ok = false;
            continue;
        }
        for name in names.split_ascii_whitespace() {
            ok &= unlink(&p.join(name)).is_ok();
        }
    }
    if ok {
        Ok(())
    } else {
        Err(invalid())
    }
}
fn apply(c: &Config, op: &str) -> io::Result<()> {
    // "log" has a separate commit point. Keep every other setting in the
    // ordered restore list, including after a journal rollback.
    let ordered: [schema::Setting; schema::PUBLIC.len() - 1] = [
        schema::AR_DIST_M,
        schema::AR_SPEED,
        schema::AR_LOW_KMH,
        schema::AR_LOW_M,
        schema::AR_HIGH_KMH,
        schema::AR_HIGH_M,
        schema::DIST_ROUND,
        schema::MEDIA_AUTO_POPUP,
        schema::CP_KEEPBT,
        schema::CP_STABILITY,
        schema::AA_VERSION,
        schema::SWITCH_AUTOPLAY,
        schema::AA_CLIMATE,
        schema::AA_SEAT_C,
        schema::AA_DPI,
        schema::AA_BUFFER,
        schema::AA_STOCK_LANES,
        schema::AA_ROUNDABOUT,
        schema::WARN_GUARD,
        schema::ARRIVAL_HOLD,
        schema::TUNNEL_GUIDE,
        schema::BOOT_CONFIRM,
        schema::CP_CLIMATE,
        schema::CP_THEME,
        schema::CP_APPEARANCE,
        schema::CP_SCALE,
        schema::CP_DOCK,
        schema::CP_FPS,
        schema::CP_NAV_DB,
    ];
    for s in ordered {
        let value = &c[s.key];
        prop::set(s.property, stored(value))?;
        match s.key {
            "aa_version" => aa_write(value)?,
            "cp_climate" => gates("cpclimate.on", value == "on")?,
            "cp_theme" => gates("cptheme.on", value == "on")?,
            _ => (),
        }
    }
    clear_if_present("persist.danpung.detail.log")?;
    for p in retired::ALL {
        match p {
            retired::CP_LANES | retired::SWITCH_KEEP => prop::set(p, "1")?,
            retired::SWITCH_AUTOENTER => prop::clear_persist(p)?,
            retired::CP_NAV_AUDIO if op != "install" => (),
            retired::BT_RELISTEN | retired::DELETE_AA => clear_if_present(p)?,
            _ if matches!(op, "defaults" | "install") => clear_if_present(p)?,
            _ => (),
        }
    }
    prop::set(schema::CLEANUP_ALIAS, stored(&c["log"]))
}
fn begin(
    c: &Config,
    op: &str,
    aa: bool,
    cp: bool,
    cc: bool,
    props: &[&str],
    aa_layouts: &[layout::Migration],
) -> io::Result<()> {
    let conf = control(CONF);
    safe_target(&conf)?;
    let backup = control(journal::BACKUP);
    let staged = control(journal::STAGED);
    let ledger = control(journal::JOURNAL);
    unlink(&backup)?;
    unlink(&staged)?;
    fs::set_permissions(control(""), fs::Permissions::from_mode(0o755))?;
    let result = (|| {
        let had = regular(&conf);
        if had {
            atomic(&backup, &fs::read(&conf)?, 0o600)?;
        }
        atomic(&staged, conf_bytes(c).as_bytes(), 0o644)?;
        let old_conf = if had { "present" } else { "absent" };
        let old_aa = if regular(&control("aa_version")) {
            aa_version()
        } else {
            "absent"
        };
        let old_cc = layout::previous_current();
        let old_cpc = regular(&control("cpclimate.on")) as u8;
        let old_theme = regular(&control("cptheme.on")) as u8;
        let mut log = format!(
            "op={op}\nold_conf={old_conf}\ntouch_aa={}\ntouch_cp={}\ntouch_cc={}\nold_aa={old_aa}\nold_cpc={old_cpc}\nold_theme={old_theme}\nold_cc={old_cc}\n",
            aa as u8, cp as u8, cc as u8
        );
        if cc {
            log.push_str(&format!(
                "old_cpcc={}\n",
                if control("cpcc.layout").is_file() {
                    layout_read("cpcc.layout")
                } else {
                    "absent".into()
                }
            ));
        }
        layout::encode(&mut log, aa_layouts)?;
        for p in props {
            let val = prop::get(p)?;
            if val.contains('\n') {
                return Err(invalid());
            }
            log.push_str(&format!("prop={p}:{}:{val}\n", exists(&persisted(p)) as u8));
        }
        atomic(&ledger, log.as_bytes(), 0o600)?;
        sync_system();
        Ok(())
    })();
    if result.is_err() && !exists(&ledger) {
        let _ = unlink(&backup);
        let _ = unlink(&staged);
    }
    result
}
fn commit() -> io::Result<()> {
    fs::rename(control(journal::STAGED), control(CONF))?;
    sync_system();
    Ok(())
}
fn finish_theme(op: &str) -> io::Result<()> {
    let log = fs::read_to_string(control(journal::JOURNAL))?;
    let old_property = log
        .lines()
        .find_map(|line| line.strip_prefix("prop=persist.danpung.cp.theme:"))
        .and_then(|record| record.split_once(':').map(|(_, value)| value));
    let old = journal_field(&log, "old_theme") == "1";
    let new = regular(&control("cptheme.on"));
    let changed = old_property
        .is_some_and(|value| old != new || (matches!(value, "0" | "1") && (value == "1") != new));
    if op == "defaults" || changed {
        let file = control("cptheme.guard");
        safe_target(&file)?;
        unlink(&file)?;
        if !prop::get("sys.danpung.cptheme.guard")?.is_empty() {
            prop::set("sys.danpung.cptheme.guard", "")?;
        }
    }
    if op == "defaults" || journal_field(&log, "touch_cp") == "1" {
        let dir = path(THEME);
        if dir.ancestors().any(Path::is_symlink) {
            return Err(invalid());
        }
        let file = dir.join("cpstd.guard");
        safe_target(&file)?;
        unlink(&file)?;
        if !prop::get("sys.danpung.cpstd.guard")?.is_empty() {
            prop::set("sys.danpung.cpstd.guard", "")?;
        }
    }
    let marker = control("cptheme1.migrated");
    if !regular(&marker) {
        atomic(&marker, b"v=1\n", 0o644)?;
    }
    // 0.9.7-r4 공조·테마 통합(S1 개발 전용화)을 비개발 상태에서 한 번 적용했다는 기록.
    let paired = control("cpclimtheme1.migrated");
    if !super::super::dev_on() && !regular(&paired) {
        atomic(&paired, b"v=1\n", 0o644)?;
    }
    Ok(())
}
fn close(op: &str) -> io::Result<()> {
    finish_theme(op)?;
    if op == "defaults" {
        nav::install(true)?;
        clear_if_present(retired::CP_NAV_AUDIO)?;
        let enabled = prop::get(schema::CLEANUP_ALIAS)? == "1" || path(SESSION).is_file();
        prop::set(schema::LOG.property, capture_value(enabled))?;
    }
    unlink(&control(journal::JOURNAL))?;
    unlink(&control(journal::BACKUP))?;
    sync_system();
    Ok(())
}
fn restore(p: &str, v: &str, had: bool) -> io::Result<()> {
    let f = persisted(p);
    if f.parent().is_some_and(Path::is_symlink) {
        return Err(invalid());
    }
    if !had && v.is_empty() {
        return clear_if_present(p);
    }
    if prop::get(p).ok().as_deref() != Some(v) || (had && !f.is_file()) {
        prop::set(p, v)?;
    }
    if !had {
        unlink(&f)?;
    }
    Ok(())
}
fn prop_line(record: &str) -> io::Result<(&str, bool, &str)> {
    let (p, rest) = record.split_once(':').ok_or_else(invalid)?;
    let (hf, v) = rest.split_once(':').ok_or_else(invalid)?;
    if p.is_empty()
        || !p
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
        || !matches!(hf, "0" | "1")
    {
        return Err(invalid());
    }
    Ok((p, hf == "1", v))
}
fn journal_field<'a>(log: &'a str, key: &str) -> &'a str {
    log.lines()
        .rev()
        .filter_map(|line| line.split_once('='))
        .find_map(|(k, v)| (k == key).then_some(v))
        .unwrap_or("")
}
fn rollback(log: &str) -> io::Result<()> {
    let field = |key| journal_field(log, key);
    let allowed = writable();
    let mut ok = true;
    for record in log.lines().filter_map(|l| l.strip_prefix("prop=")) {
        let (p, hf, v) = prop_line(record)?;
        if matches!(
            p,
            retired::SWITCH_AUTOENTER | LEGACY_USB | retired::CP_NAV_AUDIO
        ) {
            continue;
        }
        ok &= allowed.contains(&p) && restore(p, v, hf).is_ok();
    }
    if field("touch_aa") == "1" {
        ok &= aa_write(match field("old_aa") {
            "absent" | "" => "1.6",
            v => v,
        })
        .is_ok();
    }
    if field("touch_cp") == "1" {
        ok &= gates("cpclimate.on", field("old_cpc") == "1").is_ok();
        ok &= gates("cptheme.on", field("old_theme") == "1").is_ok();
    }
    if field("touch_cc") == "1" {
        if !field("old_cpcc").is_empty() {
            ok &= layout_write("cpcc.layout", field("old_cpcc")).is_ok();
        }
        ok &= layout::restore_current(field("old_cc")).is_ok();
    }
    ok &= layout::rollback(log).is_ok();
    match field("old_conf") {
        "present" => {
            let backup = control(journal::BACKUP);
            let old = regular(&backup).then(|| fs::read(backup)).transpose()?;
            if let Some(bytes) = old {
                let p = control(CONF);
                if fs::read(&p).ok().as_ref() != Some(&bytes) {
                    ok &= atomic(&p, &bytes, 0o644).is_ok();
                }
            } else {
                ok = false;
            }
        }
        "absent" => ok &= unlink(&control(CONF)).is_ok(),
        _ => (),
    }
    if !ok {
        return Err(invalid());
    }
    for name in [journal::JOURNAL, journal::BACKUP, journal::STAGED] {
        unlink(&control(name))?;
    }
    sync_system();
    Ok(())
}
pub(super) fn recover() -> io::Result<()> {
    nav::recover()?;
    let ledger = control(journal::JOURNAL);
    let staged = control(journal::STAGED);
    if !exists(&ledger) {
        unlink(&control(journal::BACKUP))?;
        return unlink(&staged);
    }
    if !regular(&ledger) {
        return Err(invalid());
    }
    safe_target(&staged)?;
    let log = fs::read_to_string(&ledger)?;
    if log.starts_with(layout::ROLLBACK_HEADER) {
        if exists(&staged) || exists(&control(journal::BACKUP)) {
            return Err(invalid());
        }
        layout::replay_receipt(&ledger)?;
        unlink(&ledger)?;
        sync_system();
        return Ok(());
    }
    let mut op = None;
    let mut usb = false;
    for l in log.lines() {
        if let Some(v) = l.strip_prefix("op=") {
            if op.is_some() || !journal::OPERATIONS.contains(&v) {
                return Err(invalid());
            }
            op = Some(v);
        } else if let Some(v) = l.strip_prefix("prop=") {
            usb |= prop_line(v)?.0 == LEGACY_USB;
        }
    }
    let op = op.ok_or_else(invalid)?;
    prop::clear_persist(retired::SWITCH_AUTOENTER)?;
    if usb {
        prop::clear_persist(LEGACY_USB)?;
    }
    if regular(&staged) {
        return rollback(&log);
    }
    let (c, migrate) = load()?;
    if migrate {
        atomic(&control(CONF), conf_bytes(&c).as_bytes(), 0o644)?;
    }
    apply(&c, op)?;
    if op == "defaults" {
        layout_write("cpcc.layout", "absent")?;
        layout_write("cc.layout", "1")?;
        clear_guards()?;
    }
    close(op)
}
fn rollback_pending() -> io::Result<()> {
    rollback(&fs::read_to_string(control(journal::JOURNAL))?)
}
fn keepbt_mark() {
    if !regular(&control("keepbt0.migrated")) {
        let _ = atomic(&control("keepbt0.migrated"), b"v=1\n", 0o644);
    }
}
pub(super) fn set(requested: &str, v: &str) -> Result<i32, &'static str> {
    if requested == schema::CP_STABILITY.key && super::super::actions::cp_stability_state().is_none() {
        return Err("무선 CarPlay 연결 안정화를 지원하는 차량인지 확인할 수 없습니다.");
    }
    let dev = super::super::dev_on();
    if !dev && DEV_ONLY.contains(&requested) {
        return Err(DEV_ONLY_REFUSED);
    }
    // 비개발 모드의 cp_climate는 cp_climate_theme와 같다(S0/S2만 허용).
    let pair = requested == CP_PAIR || (!dev && requested == "cp_climate");
    let k = if pair { "cp_climate" } else { requested };
    let s = configured(k).ok_or("허용되지 않은 설정입니다.")?;
    let (mut c, migrate) = if exists(&control(CONF)) {
        load().map_err(|_| "기존 설정 파일을 읽을 수 없습니다.")?
    } else {
        let mut c = defaults();
        nondev(&mut c, dev);
        (c, true)
    };
    if k == "aa_climate" && v == "on" && (aa_version() != "6.1" || c["aa_version"] != "6.1") {
        return Err("Android Auto 공조는 버전 요청 6.1에서만 설정할 수 있습니다.");
    }
    let aa = k == "aa_version";
    c.insert(s.key, v.to_string());
    if pair {
        c.insert("cp_theme", v.to_string());
    }
    // 정규화나 짝 맞춤으로 관문 파일과 설정이 어긋나면 두 관문을 같은 저널에서 다시 쓴다.
    let drift = [
        (schema::CP_CLIMATE, "cpclimate.on"),
        (schema::CP_THEME, "cptheme.on"),
    ]
    .into_iter()
    .any(|(setting, gate)| regular(&control(gate)) != (c[setting.key] == "on"));
    let cp = migrate || pair || drift || matches!(k, "cp_climate" | "cp_theme");
    let property = if k == "log" {
        schema::CLEANUP_ALIAS
    } else {
        s.property
    };
    let mut props = vec![property];
    let mut force = false;
    if aa && v == "1.6" {
        force = c["aa_climate"] == "on"
            || prop::get(schema::AA_CLIMATE.property).unwrap_or_default() == "1";
        c.insert("aa_climate", "off".into());
        if force {
            props.push(schema::AA_CLIMATE.property);
        }
    }
    if cp {
        for p in [schema::CP_CLIMATE.property, CP_THEME] {
            if p != s.property {
                props.push(p);
            }
        }
    }
    // 개발 모드 밖에서 load()가 접은 실험 키는 속성도 같은 트랜잭션에서 기본값으로 맞춘다.
    let folded: Vec<_> = if dev {
        Vec::new()
    } else {
        DEV_DEFAULTED
            .into_iter()
            .filter_map(configured)
            .filter(|f| f.key != k)
            .collect()
    };
    props.extend(folded.iter().map(|f| f.property));
    begin(&c, "set", aa, cp, false, &props, &[]).map_err(|_| WRITE)?;
    let apply_result = (|| {
        if k == schema::BOOT_CONFIRM.key && v == "on" {
            crate::startup::next_start().map_err(|_| WRITE)?;
        }
        prop::clear_persist(retired::SWITCH_AUTOENTER)
            .and_then(|_| prop::set(property, stored(v)))
            .map_err(|_| "값을 적용하지 못했습니다.")?;
        if aa {
            aa_write(v).map_err(|_| "AA 버전 파일을 쓸 수 없습니다.")?;
        }
        if force {
            prop::set(schema::AA_CLIMATE.property, "0").map_err(|_| "값을 적용하지 못했습니다.")?;
        }
        for f in &folded {
            prop::set(f.property, stored(&c[f.key])).map_err(|_| "값을 적용하지 못했습니다.")?;
        }
        for (setting, gate) in [
            (schema::CP_CLIMATE, "cpclimate.on"),
            (schema::CP_THEME, "cptheme.on"),
        ] {
            if cp || setting.key == k {
                let value = &c[setting.key];
                if setting.key != k {
                    prop::set(setting.property, stored(value)).map_err(|_| CP_SWITCH)?;
                }
                gates(gate, value == "on").map_err(|_| CP_SWITCH)?;
            }
        }
        commit().map_err(|_| WRITE)
    })();
    if let Err(msg) = apply_result {
        if exists(&control(journal::STAGED)) {
            let _ = rollback_pending();
        }
        return Err(msg);
    }
    close("set").map_err(|_| "설정 트랜잭션 정리를 마치지 못했습니다. 잠시 후 다시 시도하세요.")?;
    if k == "cp_keepbt" {
        keepbt_mark();
    }
    if (k == "aa_climate" || force) && clear_guards().is_err() {
        replyln!("주의: Android Auto 공조의 보호 기록을 지우지 못했습니다. Android Auto를 한 번 연결했다 끊은 뒤 다시 켜 주세요.");
    }
    if pair {
        replyln!(
            "설정했습니다: cp_climate={v}, cp_theme={v} (CarPlay {})",
            if v == "on" { "S2" } else { "S0" }
        );
    } else if k == schema::CP_STABILITY.key {
        replyln!("다음 무선 CarPlay 연결부터 적용됩니다.");
    } else {
        replyln!("설정했습니다: {k}={v}");
    }
    Ok(if k == "log" { RECONCILE } else { 0 })
}
pub(super) fn reset() -> Result<bool, &'static str> {
    let c = defaults();
    let old = prop::get(schema::CLEANUP_ALIAS).unwrap_or_default();
    begin(&c, "defaults", true, true, true, &writable(), &[]).map_err(|_| WRITE)?;
    if apply(&c, "defaults")
        .and_then(|_| layout_write("cc.layout", "1"))
        .and_then(|_| layout_write("cpcc.layout", "absent"))
        .is_err()
    {
        let _ = rollback_pending();
        return Err("기본값을 적용하지 못했습니다.");
    }
    if commit().is_err() {
        if exists(&control(journal::STAGED)) {
            let _ = rollback_pending();
        }
        return Err(WRITE);
    }
    clear_guards().map_err(|_|"기본 설정은 저장했으나 Android Auto 공조 보호 기록을 지우지 못했습니다. 잠시 후 기본값 복원을 다시 실행하세요.")?;
    close("defaults")
        .map_err(|_| "설정 복원 트랜잭션 정리를 마치지 못했습니다. 잠시 후 다시 시도하세요.")?;
    keepbt_mark();
    Ok(old == "1")
}

pub(super) fn finish_idle() -> io::Result<()> {
    unlink(&path("/data/nemesis/danpung-log/run/paused"))?;
    if path(SESSION).is_file() {
        replyln!("진행 중인 기록 구간을 유지합니다.");
    } else {
        super::super::jobs::stop_idle_logger()?;
        replyln!("필요할 때만 기록으로 맞췄습니다.");
        if super::super::unsaved() {
            replyln!("저장하지 않은 기록이 남아 있습니다.");
        }
    }
    Ok(())
}

pub(super) fn install(mode: InstallMode) -> io::Result<()> {
    recover()?;
    // Older builds selected a CarPlay audio mode by this file. Remove only the entry.
    unlink(&control("cp_nav_audio"))?;
    // 보관 설정과 중단된 트랜잭션을 복구한 후, 설정 파일이 없을 때만 신규 설치로 본다.
    let mut c = match fs::symlink_metadata(control(CONF)) {
        Ok(_) => load()?.0,
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            let mut initial = defaults();
            if mode == InstallMode::NativeRelease {
                initial.insert("cp_climate", "on".into());
                initial.insert("cp_theme", "on".into());
            }
            initial
        }
        Err(e) => return Err(e),
    };
    let dpi_marker = control("dpi216.migrated");
    let bt_marker = control("keepbt0.migrated");
    for marker in [&dpi_marker, &bt_marker] {
        safe_target(marker)?;
    }
    if !regular(&dpi_marker) {
        c.insert("aa_dpi", "216".into());
    }
    // R5 stored the on/off choice as a zero/nonzero duration. Import only
    // that choice once. R6 durations are retired and cannot control the
    // OEM tunnel signal. An explicit common switch always wins.
    nav::recover()?;
    let saved = fs::read_to_string(control(CONF)).unwrap_or_default();
    let seen = |key: &str| {
        saved.trim_start_matches('\u{feff}').lines().any(|line| {
            line.split_once('=').is_some_and(|(k, _)| k.trim().eq_ignore_ascii_case(key))
        })
    };
    if !seen("tunnel_guide") {
        let on = nav::prior_tunnel()
            .map(|(limit, _)| limit != 0)
            .unwrap_or(mode == InstallMode::FastTest);
        if on {
            c.insert("tunnel_guide", "on".into());
        }
    }
    if mode == InstallMode::FastTest {
        if !seen("arrival_hold") {
            c.insert("arrival_hold", "on".into());
        }
        for (key, value) in [
            ("cp_climate", "on"),
            ("cp_theme", "on"),
            ("cp_dock", "left"),
            ("cp_appearance", "auto"),
            ("cp_fps", "60"),
        ] {
            c.insert(key, value.into());
        }
    }
    // 동일한 설정을 재적용할 때 기존 CarPlay 보호 상태를 지우지 않는다.
    let touch_cp = [
        (schema::CP_CLIMATE, "cpclimate.on"),
        (schema::CP_THEME, "cptheme.on"),
    ]
    .into_iter()
    .any(|(s, name)| regular(&control(name)) != (c[s.key] == "on"));
    let aa_layouts = layout::pending_migrations();
    begin(&c, "set", true, touch_cp, false, &writable(), &aa_layouts)?;
    let active = regular(&path(SESSION)) || (c["log"] == "on"
        && super::super::first(&super::super::runfile("paused")) != super::super::boot());
    if let Err(e) = apply(&c, "install")
        .and_then(|_| prop::set(schema::LOG.property, capture_value(active)))
        .and_then(|_| {
            // Do not replace stored layouts unless their rollback record was secured first.
            // Readers already normalize safe legacy values if a file cannot be migrated on disk.
            let _ = layout::migrate(&aa_layouts);
            commit()
        })
    {
        if exists(&control(journal::STAGED)) {
            rollback_pending()?;
        }
        return Err(e);
    }
    close("set")?;
    nav::install(false)?;
    // Diagnostic-only marker follows verified dev.mode on install and mode changes.
    // A failed write must not break the user's navigation settings.
    let _ = prop::set("sys.danpung.diag", if super::super::dev_on() { "1" } else { "0" });
    for marker in [dpi_marker, bt_marker] {
        if !regular(&marker) {
            atomic(&marker, b"v=1\n", 0o644)?;
        }
    }
    Ok(())
}

pub(super) fn retire(key: &str) -> io::Result<()> {
    let property = retired_property(key).ok_or_else(invalid)?;
    if property == retired::CP_NAV_AUDIO {
        unlink(&control("cp_nav_audio"))?;
    }
    match property {
        retired::CP_LANES | retired::SWITCH_KEEP => prop::set(property, "1")?,
        retired::SWITCH_AUTOENTER => prop::clear_persist(property)?,
        _ => clear_if_present(property)?,
    }
    if exists(&control(CONF)) {
        let (c, _) = load()?;
        atomic(&control(CONF), conf_bytes(&c).as_bytes(), 0o644)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn theme_off_cleanup_preserves_airplay_identity_cache() {
        let dir = std::env::temp_dir().join(format!("dcore-theme-off-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let kept = ["cpc-airplay", "cpc-airplay.tmp", "cpc-airplay.keep"];
        let removed = [
            "danpung-theme.ready",
            "danpung-theme.ready.tmp",
            "danpung-theme.reply",
            "danpung-theme.reply.tmp",
            "cpc-vs-3.key",
            "cpc-vs-3.key.tmp",
            "danpung-theme.gate",
            "danpung-theme.gate.tmp",
        ];
        for name in kept.into_iter().chain(removed) {
            fs::write(dir.join(name), b"marker\n").unwrap();
        }
        clear_private_in(&dir, THEME_OFF_CLEANUP).unwrap();
        for name in kept {
            assert!(dir.join(name).is_file(), "{name} must be preserved on cp_theme=off");
        }
        for name in removed {
            assert!(!dir.join(name).exists(), "{name} must be removed on cp_theme=off");
        }
        let _ = fs::remove_dir_all(&dir);
    }
}
