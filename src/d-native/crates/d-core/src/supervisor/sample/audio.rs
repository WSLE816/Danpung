// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;

fn number(s: &str, max: i32) -> i32 {
    s.parse::<i32>()
        .ok()
        .filter(|n| (0..=max).contains(n) && n.to_string() == s)
        .unwrap_or(-1)
}
fn key(s: &str, label: &str, max: i32) -> Option<i32> {
    Some(number(
        s.split_once(label)?
            .1
            .split_whitespace()
            .next()
            .unwrap_or(""),
        max,
    ))
}
fn focus(package: &str) -> i32 {
    match package {
        "" | "null" => 0,
        "com.google.android.projection.sink" => 1,
        "com.daudio.app.dipo" => 2,
        "com.mnsoft.navi" => 3,
        "com.android.bluetooth" => 4,
        "com.daudio.app.voicememo" => 5,
        "com.android.rear_care" => 6,
        _ => 7,
    }
}
// USB export withholds any row that contains `vin=`. A field name must not end in it.
fn fields(micom: &str, android: &str) -> (String, Vec<String>, bool) {
    let mut ctrl = [-1; 5];
    let mut stack = [[-1; 3]; 2];
    let mut groups = Vec::new();
    for row in micom.lines() {
        for (slot, (k, max)) in ctrl.iter_mut().zip([
            ("  mVolume: ", 99999),
            ("  mMute: ", 99999),
            ("  mIsNaviModeOn: ", 255),
            ("  mIsGvlsModeOn: ", 255),
            ("  mIsNaviVolumeAdjustable: ", 255),
        ]) {
            if let Some(v) = key(row, k, max) {
                *slot = v;
            }
        }
        for (slots, (label, entry)) in stack.iter_mut().zip([
            ("[AudioStack]", "[Audio stack] : i["),
            ("[NaviAudioStack]", "[Navi stack] : i["),
        ]) {
            if row.contains(label) {
                slots[0] = 0;
            }
            if row.contains(entry) {
                let k = row
                    .split_once("] , AudioType : ")
                    .map_or(-1, |(_, s)| number(s.split(',').next().unwrap_or(""), 255));
                if slots[0] <= 0 {
                    slots[1] = k;
                }
                slots[2] = k;
                slots[0] = (slots[0].max(0) + 1).min(64);
            }
        }
        if groups.len() < 16 && row.contains("slot[") {
            let slots = row
                .split("slot[")
                .skip(1)
                .take(8)
                .map(|s| {
                    s.split_once("]=")
                        .map_or(-1, |(_, v)| number(v.split(',').next().unwrap_or(""), 255))
                        .to_string()
                })
                .collect::<Vec<_>>();
            groups.push(slots.join(","));
        }
    }
    let mut focusn: i32 = -1;
    let mut top = -1;
    let mut streams = [[-1; 2]; 5];
    let mut selected = None;
    for row in android.lines() {
        if row.starts_with("Audio Focus stack entries") {
            focusn = 0;
        }
        if row.starts_with("  source:") {
            focusn = (focusn.max(0) + 1).min(64);
            top = row
                .split_once(" -- pack: ")
                .map_or(-1, |(_, s)| focus(s.split(" -- ").next().unwrap_or("")));
        }
        if row.starts_with("- STREAM_") {
            selected = [
                "- STREAM_MUSIC:",
                "- STREAM_DiPO:",
                "- STREAM_DiPOALT:",
                "- STREAM_NAVI:",
                "- STREAM_GVLS_TTS:",
            ]
            .iter()
            .position(|&s| s == row);
        } else if let Some(i) = selected {
            if let Some(v) = row.strip_prefix("   Mute count: ") {
                streams[i][1] = number(v, 255);
            }
            if let Some(v) = row.strip_prefix("   Current: ") {
                streams[i][0] = number(
                    v.split_once(": ")
                        .map_or(v, |(_, s)| s)
                        .split(',')
                        .next()
                        .unwrap_or(""),
                    255,
                );
                selected = None;
            }
        }
    }
    let pairs = streams.map(|[n, m]| format!("{n}/{m}"));
    let [vol, mute, navimode, gvls, naviadj] = ctrl;
    let [[stackn, stackfirst, stacklast], [navcount, navifirst, navilast]] = stack;
    let [music, dipo, dipoalt, navi, gvlstts] = pairs;
    let observed = ctrl
        .iter()
        .chain(stack.iter().flatten())
        .chain(streams.iter().flatten())
        .any(|&n| n >= 0)
        || focusn >= 0;
    (format!("vol={vol} mute={mute} navimode={navimode} gvls={gvls} naviadj={naviadj} stackn={stackn} stackfirst={stackfirst} stacklast={stacklast} navcount={navcount} navifirst={navifirst} navilast={navilast} music={music} dipo={dipo} dipoalt={dipoalt} navi={navi} gvlstts={gvlstts} focusn={focusn} focustop={top}"),groups,observed)
}
fn underruns(dump: &str) -> i64 {
    let mut on = false;
    let mut total = -1i64;
    for row in dump.lines() {
        if row.contains("UndFrmCnt") {
            on = true;
            total = total.max(0);
            continue;
        }
        if !on {
            continue;
        }
        let words: Vec<_> = row.split_whitespace().collect();
        let n = words.last().map_or(-1, |s| number(s, 999999999));
        if words.len() < 2 || n < 0 {
            on = false;
        } else if total < 1000000000 {
            total += n as i64;
        }
    }
    total
}
const DISPLAY: [&str; 47] = [
    "NO SYMBOL",
    "NO INFO",
    "DIRECTION TO DESTINATION",
    "ARRIVED",
    "NEAR DESTINATION",
    "ARRIVED DESTINATION OFF MAP",
    "OFF ROAD",
    "OFF MAP",
    "NO ROUTE GUIDANCE(COMPASS)",
    "CALC ROUTE",
    "RECALC ROUTE",
    "FOLLOW STREET",
    "CHANGE LANE",
    "TURN",
    "TURN ON MAIN ROAD",
    "TURN COMBINATION 1",
    "TURN COMBINATION 2",
    "EXIT RIGHT",
    "EXIT LEFT",
    "EXIT RIGHT COMBINATION 1",
    "EXIT RIGHT COMBINATION 2",
    "EXIT LEFT COMBINATION 1",
    "EXIT LEFT COMBINATION 2",
    "SERVICE ROAD RIGHT",
    "SERVICE ROAD LEFT",
    "FORK-2",
    "FORK-3",
    "ROUNDABOUT Trs RIGHT",
    "ROUNDABOUT Trs LEFT",
    "SQUARE Trs RIGHT",
    "SQUARE Trs LEFT",
    "U TURN",
    "EXIT ROUNABOUT Trs RIGHT",
    "EXIT ROUNDABOUT Trs LEFT",
    "PREPARE TURN",
    "PREPARE ROUNDABOUT",
    "PREPARE EXIT",
    "PREPARE SQUARE",
    "PREPARE U TURN",
    "EXIT RIGHT RAMP UP",
    "EXIT RIGHT RAMP DOWN",
    "EXIT LEFT RAMP UP",
    "EXIT LEFT RAMP DOWN",
    "OVERPASS RIGHT",
    "OVERPASS LEFT",
    "UNDERPASS RIGHT",
    "UNDERPASS LEFT",
];
fn cluster(dump: &str) -> Option<String> {
    let mut ty = None;
    let (mut side, mut d10, mut unit, mut bar, mut tbar) = (-1, -1, -1, -1, -1);
    for row in dump.lines() {
        let Some((k, v)) = row.trim().split_once("= ") else {
            continue;
        };
        match k.trim() {
            "Display Type" => {
                ty = Some(
                    DISPLAY
                        .iter()
                        .position(|s| *s == v)
                        .map(|n| n as i32)
                        .or_else(|| {
                            i32::from_str_radix(
                                v.strip_prefix("Unknown display type(0x")?
                                    .strip_suffix(')')?,
                                16,
                            )
                            .ok()
                            .filter(|n| *n <= 255)
                        })
                        .unwrap_or(-1),
                )
            }
            "CombisideStreet" if v.len() == 2 => side = i32::from_str_radix(v, 16).unwrap_or(-1),
            "Distance" => {
                if let Some((n, u)) = v.split_once(' ') {
                    unit = match u {
                        "METER" => 0,
                        "KILO METER" => 1,
                        "MILE" => 2,
                        _ => -1,
                    };
                    d10 = n
                        .parse::<f64>()
                        .ok()
                        .filter(|v| v.is_finite() && (0.0..=999999.99).contains(v))
                        .map_or(-1, |v| (v * 10.) as i32)
                }
            }
            "BarGraph Level" => bar = number(v, 999),
            "BarGraphLevel" if tbar < 0 => {
                tbar = number(v.split_whitespace().next().unwrap_or(""), 999)
            }
            _ => (),
        }
    }
    Some(format!(
        "type={} side={side} d10={d10} unit={unit} bar={bar} tbar={tbar}",
        ty?
    ))
}
pub(super) fn run(dir: &Path, stop: &AtomicBool) {
    let mut last = String::new();
    let mut last_cluster = String::new();
    let mut trigger = [String::new(), String::new()];
    let mut last_at = -100i64;
    let mut last_under = -100;
    let mut alines = 0;
    let mut clines = 0;
    let dump = |svc: &str| query("/system/bin/dumpsys", &[svc], stop, 1024 * 1024);
    while !stop.load(Ordering::Acquire) {
        let up = up_raw();
        let seconds = up
            .split('.')
            .next()
            .and_then(|s| s.parse::<i64>().ok())
            .unwrap_or(0);
        if read(&dir.join("near"))
            .trim_end()
            .parse::<i64>()
            .is_ok_and(|n| (0..=5).contains(&(seconds - n)))
        {
            if let Some(v) = cluster(&dump("com.hkmc.micom.cluster")) {
                if v != last_cluster {
                    let _ = append(
                        dir,
                        "cluster.txt",
                        &format!("up={up} clusterdump v=2 {v}"),
                        &mut clines,
                        4096,
                    );
                    if let Some(log) = dir.parent().and_then(Path::parent) {
                        let _ = atomic(
                            &log.join("run/cluster.last"),
                            format!("up={up} {v}\n").as_bytes(),
                        );
                    }
                    last_cluster = v;
                }
            }
        }
        for (i, (name, previous)) in ["audiowant.mark", "audiowant"].into_iter().zip(&mut trigger).enumerate() {
            if stop.load(Ordering::Acquire) {
                return;
            }
            let raw = read(&dir.join(name));
            let line = raw.trim_end();
            if line.is_empty() || line == *previous {
                continue;
            }
            let Some((time, why)) = line.split_once(' ') else {
                continue;
            };
            if time.parse::<u64>().is_err()
                || !(i == 0 && why == "1" || i == 1 && matches!(why, "2" | "3" | "4"))
            {
                continue;
            }
            if i == 1 {
                *previous = line.into();
            }
            if seconds - last_at <= if i == 0 { 2 } else { 10 } {
                continue;
            }
            *previous = line.into();
            let (v, groups, observed) = fields(&dump("com.hkmc.micom.audiosetup"), &dump("audio"));
            let under = if i == 0 && seconds - last_under >= 30 {
                last_under = seconds;
                underruns(&dump("media.audio_flinger"))
            } else {
                -1
            };
            last_at = seconds;
            if i == 1 && (!observed || last == v) {
                continue;
            }
            let _ = append(
                dir,
                "audio.txt",
                &format!("up={up} audiodump v=2 why={why} {v} under={under}"),
                &mut alines,
                1024,
            );
            last = v;
            if i == 0 {
                for (k, slots) in groups.iter().enumerate() {
                    let _ = append(
                        dir,
                        "audio.txt",
                        &format!("up={up} audiogroup v=1 k={k} slots={slots}"),
                        &mut alines,
                        1024,
                    );
                }
            }
        }
        if !stop.load(Ordering::Acquire) {
            thread::park_timeout(Duration::from_secs(1));
        }
    }
}

#[test]
fn every_field_name_passes_the_usb_privacy_filter() {
    let (fields, _, _) = fields("[NaviAudioStack]\n[Navi stack] : i[0] , AudioType : 45, x", "");
    let row = format!("up=1.00 audiodump v=2 why=1 {fields} under=-1");
    assert!(row.contains(" navcount=1 navifirst=45 "));
    for name in ["audio.txt", "audio.txt.1"] {
        assert_eq!(crate::logd::export_line(name, row.as_bytes()), row.as_bytes());
        let private = row.replace("navcount=1", "vin=KMHTEST00AB123456");
        assert_eq!(&*crate::logd::export_line(name, private.as_bytes()), b"<WITHHELD>");
    }
}
