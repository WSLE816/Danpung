// SPDX-License-Identifier: GPL-3.0-or-later
//! 마지막으로 관측한 앱별 시간만 수집한다. 캐시 사용 시 이전 기록이 남을 수 있다.
//! 포터의 ms 배열에는 JVM 시작과 dexopt가 포함되지 않는다.
use super::{open_file, path};
use crate::hooks::APPS;
use std::fmt::Write;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;

fn millis(raw: &str) -> Option<u32> {
    if raw.is_empty() || raw.len() > 8 || !raw.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    raw.parse().ok()
}

fn fast(row: &str) -> Option<(&str, [u32; 3])> {
    let mut f = row.strip_prefix("dplptime v=1 app=")?.split(' ');
    let app = f.next()?;
    let restore = millis(f.next()?.strip_prefix("restore_ms=")?)?;
    let dexopt = millis(f.next()?.strip_prefix("dexopt_ms=")?)?;
    let total = millis(f.next()?.strip_prefix("total_ms=")?)?;
    (f.next().is_none() && APPS.contains(&app) && restore + dexopt <= total)
        .then_some((app, [restore, dexopt, total]))
}

// Recognize only the four ordered string fields emitted by Main.serveOne.
// Never copy any JSON text, paths or other porter diagnostics into sysinfo.
fn porter(text: &str) -> Option<[u32; 4]> {
    let (_, rest) = text.split_once("\"ms\"")?;
    if rest.contains("\"ms\"") { return None; }
    let (values, _) = rest.trim_start().strip_prefix(':')?.trim_start().strip_prefix('[')?.split_once(']')?;
    let mut fields = values.split(',');
    let mut out = [0; 4];
    for (v, key) in out.iter_mut().zip(["deodex+text ", "names ", "port ", "check+build "]) {
        let value = fields.next()?.trim().strip_prefix('"')?.strip_suffix('"')?;
        *v = millis(value.strip_prefix(key)?)?;
    }
    fields.next().is_none().then_some(out)
}

fn tail(file: &Path) -> Option<Vec<u8>> {
    const LIMIT: u64 = 64 * 1024;
    let mut f = open_file(file).ok()?;
    let len = f.metadata().ok()?.len();
    let skip = len.saturating_sub(LIMIT);
    f.seek(SeekFrom::Start(skip)).ok()?;
    let mut data = Vec::new();
    f.take(LIMIT).read_to_end(&mut data).ok()?;
    if skip != 0 {
        let first = data.iter().position(|b| *b == b'\n')?;
        data.drain(..=first);
    }
    Some(data)
}

pub(super) fn append(out: &mut String) {
    let dir = path("/data/nemesis/logs");
    let mut rows = [None; APPS.len()];
    if let Some(data) = tail(&dir.join("livepatch-danpung.log")) {
        for line in data.split(|b| *b == b'\n') {
            let Some((name, times)) = std::str::from_utf8(line).ok().and_then(fast) else { continue };
            if let Some(i) = APPS.iter().position(|app| *app == name) {
                rows[i] = Some(times);
            }
        }
    }
    for (app, times) in APPS.iter().zip(rows) {
        if let Some([restore, dexopt, total]) = times {
            let _ = writeln!(out, "last_fast_ms.{app}={restore} {dexopt} {total}");
        }
        if let Some(data) = tail(&dir.join(format!("porter-danpung-{app}.json"))) {
            if let Some([read, names, port, build]) = std::str::from_utf8(&data).ok().and_then(porter) {
                let _ = writeln!(out, "last_porter_ms.{app}={read} {names} {port} {build}");
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn install_ms_are_numeric_and_bounded() {
        let line = "dplptime v=1 app=HKMC_GPM restore_ms=5 dexopt_ms=10 total_ms=21";
        assert_eq!(fast(line), Some(("HKMC_GPM", [5, 10, 21])));
        for bad in ["unknown", "HKMC_GPM\n", "HKMC_GPM/.."] {
            assert!(fast(&line.replace("HKMC_GPM", bad)).is_none());
        }
        for bad in ["-1", "1", "5 6", "999999999", "6x"] {
            assert!(fast(&line.replace("21", bad)).is_none());
        }
        let json = r#"{"ms": [ "deodex+text 3", "names 0", "port 123", "check+build 44" ], "skip":"test"}"#;
        assert_eq!(porter(json), Some([3, 0, 123, 44]));
        assert!(porter(&json.repeat(2)).is_none());
        assert!(porter(&json.replace("123", "secret")).is_none());
        assert!(porter(&json.replace("names", "unknown")).is_none());
    }
}
