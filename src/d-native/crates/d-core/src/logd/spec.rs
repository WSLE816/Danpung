// SPDX-License-Identifier: GPL-3.0-or-later
//! `DCore logd --spec`: 태그·규칙 ID·통계 스키마·회전 상한을 결정론적 JSON으로 낸다(C-15).

use super::{BASIC_TAG_SPEC, DETAIL_TAG_SPEC};
use std::io::Write;

/// 규칙 ID와 한 줄 요약(셸 오라클 `logfilter.sh`·`detailfilter.sh` 기준).
const BASIC_RULES: &[(&str, &str)] = &[
    ("B-01", "reject >2048 B, control bytes, no ': ', prefix not 6 fields, bad DATE/CLOCK/PID/TID"),
    ("B-02", "unclassified lines rejected; only 26 fixed per-tag counters kept"),
    ("B-03", "fixed_fields records: exact key order/count, canonical in-range decimals"),
    ("B-04", "safe_symbol allow-listed code identifiers only"),
    ("B-05", "has_vin: 17 VIN chars with a digit"),
    ("B-06", "known_process allow-list else <other-process>"),
    ("B-07", "module_path fixed library paths only"),
    ("B-08", "java crash lines redacted to class/frame/limited refs"),
    ("B-09", "native crash: signal allow-list, hex32, module_path"),
    ("B-10", "dalvikvm diagnostics redacted, <=4 safe symbols"),
    ("B-11", "ActivityManager AA/BT/BTSettings lifecycle only"),
    ("B-12", "own_line key allow-list and per-key value grammar"),
    ("B-13", "own_line scrub: <MAC>, <VIN>, digits to # for phone/9-digit/dotted"),
    ("B-14", "BT addresses mapped to device numbers, never stored"),
    ("B-15", "app names reduced to enums"),
    ("B-16", "unclassified iAP2 E lines: length/class counters only"),
    ("B-17", "cp_boot_sockets: port match and state bits only"),
    ("B-18", "live.kv: numbers, stamps and validated record copies"),
    ("B-19", "display_diag: validated CarPlay/AA appearance records reassembled"),
];

const DETAIL_RULES: &[(&str, &str)] = &[
    ("D-01", "ClusterManager/ClusterService text dropped, numbers to sessions"),
    ("D-02", "projection owner text uses numeric basic classifier; media text summarized"),
    ("D-03", "private detail fields withheld, <=16 numeric labels kept"),
    ("D-04", "media title/artist/album keywords drop the line"),
    ("D-05", "mask complete input before 512 B output cap"),
    ("D-06", "UsbHostManager/UsbDeviceManager/WifiService text dropped"),
    ("D-07", "SPP address and byte dumps, iAP2 link data discarded before rate limiting"),
    ("D-08", "hex dumps dropped"),
    ("D-09", "network text (SSID/PSK/IPv4/IPv6/wlx) withheld"),
    ("D-10", "secrets, 0x4301/17153, cpc-airplay, base64 withheld"),
    ("D-11", "ActivityManager allow-list"),
    ("D-12", "per-tag device names to <NAME>"),
    ("D-13", "mask_line word masking (MAC/HEX/ID/IPV6LL/NUM/SERIAL)"),
    ("D-14", "residual pattern fails closed: <WITHHELD mask failed>"),
    ("D-15", "session/signal/reconnect/PCM records numbers and enums only"),
    ("D-16", "validated display_diag lines exempt from mask_line"),
    ("D-17", "lane/owner/switch schemas projected; unmatched private text withheld"),
    ("D-18", "high signal transport, projection and numeric diagnostics exempt from rate buckets"),
];

const BASIC_STATS: &str = "version input_lines accepted_lines rejected_lines oversized_lines redacted_lines skipped_lines last_stamp last_stamp_lines filter_utime filter_stime crash_syncs nav_accepted_lines nav_accepted_bytes nav_retained_lines nav_retained_bytes nav_discarded_lines nav_discarded_bytes nav_rotations nav_first_retained nav_last_retained nav_chunk_line_limit nav_chunk_byte_limit nav_file_limit event_accepted_lines event_accepted_bytes event_retained_lines event_retained_bytes event_discarded_lines event_discarded_bytes event_rotations event_first_retained event_last_retained event_chunk_line_limit event_chunk_byte_limit event_file_limit event_first_lines event_first_bytes event_first_limit_reached event_first_first event_first_last event_first_line_limit event_first_byte_limit event_first_repeat_dropped system_event_lines hud_budget_per_minute hud_budget_dropped_lines btdev_count btdev_ask_count btdev_unanswered audio_suppressed iap2_5204 iap2_nomatch_other iap2_suppressed iap2_reject_len_0_31 iap2_reject_len_32_63 iap2_reject_len_64_127 iap2_reject_len_128_up iap2_reject_class_handlemsg iap2_reject_class_control iap2_reject_class_reject iap2_reject_class_other patdiag_trailing_space rejected_tag_androidruntime rejected_tag_libc rejected_tag_debug rejected_tag_dalvikvm rejected_tag_activitymanager rejected_tag_aaprojection rejected_tag_carplayservice rejected_tag_mountservice rejected_tag_a2dpstatemachine rejected_tag_mediafocuscontrol rejected_tag_danpungppswitch rejected_tag_danpungppowner rejected_tag_danpunglane rejected_tag_danpungcplanes rejected_tag_danpungppdelete rejected_tag_ev6aac rejected_tag_phoneprojection rejected_tag_dipomanager rejected_tag_danpungpattern rejected_tag_micomaudiomanager rejected_tag_carplay rejected_tag_galreceiver rejected_tag_iap2 rejected_tag_btcmservice rejected_tag_btcmstatemachine rejected_tag_other";

const DETAIL_STATS: &str = "version input_lines stored_lines stored_bytes rotations rotated_out_lines rotated_out_bytes rate_dropped rate_dropped_iap2 rate_limit iap2_rate_limit blank_dropped session_exempt signal_lines signal_repeats pcm_counts_v1 navaudio hud_av_dropped reconnect_dropped withheld_lines masked_lines name_lines dump_dropped am_dropped shape_rejected cut_lines skipped_lines write_failed session_lines max_lag_s restarts first_stamp last_stamp processed_stamp filter_utime filter_stime file_lines file_bytes file_limit file_byte_limit file_line_limit";

/// (파일, 개수, 줄 상한, 바이트 상한).
const BASIC_ROT: &[(&str, u32, u32, u32)] = &[
    ("navlog.txt", 8, 16384, 2097152),
    ("events.txt", 4, 2048, 1048576),
    ("events-first.txt", 1, 256, 524288),
];
const DETAIL_ROT: &[(&str, u32, u32, u32)] = &[
    ("detail.txt", 8, 32768, 2097152),
    ("sessions.txt", 2, 1024, 0),
    ("faults/fault-*.txt", 2, 512, 0),
];

fn esc(out: &mut String, s: &str) {
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            _ => out.push(c),
        }
    }
    out.push('"');
}

fn list<T>(out: &mut String, items: &[T], mut each: impl FnMut(&mut String, &T)) {
    out.push('[');
    for (i, x) in items.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        each(out, x);
    }
    out.push(']');
}

fn part(
    out: &mut String,
    name: &str,
    tags: &[(&str, u8)],
    rules: &[(&str, &str)],
    stats: (&str, u32, &str),
    rot: &[(&str, u32, u32, u32)],
) {
    let (file, version, keys) = stats;
    esc(out, name);
    out.push_str(":{\"tags\":");
    list(out, tags, |o, (t, p)| {
        o.push('[');
        esc(o, t);
        o.push(',');
        esc(o, ["V", "D", "I", "W", "E", "F"].get(usize::from(p.saturating_sub(2))).copied().unwrap_or("V"));
        o.push(']');
    });
    out.push_str(",\"rules\":");
    list(out, rules, |o, (id, text)| {
        o.push_str("{\"id\":");
        esc(o, id);
        o.push_str(",\"rule\":");
        esc(o, text);
        o.push('}');
    });
    out.push_str(",\"stats\":{\"file\":");
    esc(out, file);
    out.push_str(&format!(",\"version\":{version},\"keys\":"));
    let keys: Vec<&str> = keys.split(' ').collect();
    list(out, &keys, |o, k| esc(o, k));
    out.push_str(&format!(",\"count\":{}}},\"rotation\":", keys.len()));
    list(out, rot, |o, (f, n, l, b)| {
        o.push_str("{\"file\":");
        esc(o, f);
        o.push_str(&format!(",\"files\":{n},\"lines\":{l},\"bytes\":{b}}}"));
    });
    out.push('}');
}

pub(crate) fn json() -> String {
    let mut o = String::from("{\"schema\":\"danpung-logd-spec\",\"version\":1,");
    part(&mut o, "basic", BASIC_TAG_SPEC, BASIC_RULES, ("filter.stats", 3, BASIC_STATS), BASIC_ROT);
    o.push(',');
    part(&mut o, "detail", DETAIL_TAG_SPEC, DETAIL_RULES, ("detail.stats", 1, DETAIL_STATS), DETAIL_ROT);
    o.push_str("}\n");
    o
}

pub(crate) fn print() -> i32 {
    i32::from(std::io::stdout().write_all(json().as_bytes()).is_err())
}

#[cfg(test)]
mod tests {
    #[test]
    fn deterministic() {
        let a = super::json();
        assert_eq!(a, super::json());
        assert!(a.contains("\"B-19\"") && a.contains("\"D-17\""));
        assert!(a.ends_with("}\n"));
    }
}
