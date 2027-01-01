// SPDX-License-Identifier: GPL-3.0-or-later
//! One tag lookup per kernel record. Both the recording service and the
//! retrospective health log use the same admission rules, including unknown
//! OEM tags carrying a recognized numeric envelope.

use super::{high_signal, BASIC_TAG_SPEC, DETAIL_TAG_SPEC};
#[cfg(test)]
use super::shared::numeric_diagnostic;
use crate::sys::logger::Entry;

#[derive(Clone, Copy)]
struct Levels {
    tag: &'static [u8],
    basic: u8,
    detail: u8,
}

const EMPTY: Levels = Levels {
    tag: b"",
    basic: u8::MAX,
    detail: u8::MAX,
};

const fn bucket(tag: &[u8]) -> u8 {
    let mut h = 0u8;
    let mut i = 0;
    while i < tag.len() {
        h = h.wrapping_mul(31).wrapping_add(tag[i]);
        i += 1;
    }
    h
}

const fn exact_tag(left: &[u8], right: &[u8]) -> bool {
    if left.len() != right.len() {
        return false;
    }
    let mut i = 0;
    while i < left.len() {
        if left[i] != right[i] {
            return false;
        }
        i += 1;
    }
    true
}

const BUCKETS: [Levels; 256] = {
    assert!(BASIC_TAG_SPEC.len() + DETAIL_TAG_SPEC.len() < 256);
    let mut tags = [EMPTY; 256];
    let mut i = 0;
    while i < BASIC_TAG_SPEC.len() + DETAIL_TAG_SPEC.len() {
        let basic = i < BASIC_TAG_SPEC.len();
        let (tag, level) = if basic {
            BASIC_TAG_SPEC[i]
        } else {
            DETAIL_TAG_SPEC[i - BASIC_TAG_SPEC.len()]
        };
        assert!(!tag.is_empty() && tag.len() <= 64);
        let key = tag.as_bytes();
        let mut slot = bucket(key);
        loop {
            let item = &mut tags[slot as usize];
            if item.tag.is_empty() || exact_tag(item.tag, key) {
                item.tag = key;
                if basic {
                    assert!(item.basic == u8::MAX);
                    item.basic = level;
                } else {
                    assert!(item.detail == u8::MAX);
                    item.detail = level;
                }
                break;
            }
            slot = slot.wrapping_add(1);
        }
        i += 1;
    }
    tags
};

// Keep the original 256-way probe sequence. Most buckets have no tag;
// an empty slot needs just a single byte rather than a full slice and
// two priority thresholds. The compiler builds both arrays, not logd.
const LABELS: usize = {
    let mut n = 0;
    let mut i = 0;
    while i < BUCKETS.len() {
        if !BUCKETS[i].tag.is_empty() {
            n += 1;
        }
        i += 1;
    }
    n
};

struct Index {
    slot: [u8; 256],
    entries: [Levels; LABELS],
}

static TAGS: Index = {
    let mut index = Index { slot: [u8::MAX; 256], entries: [EMPTY; LABELS] };
    let mut n = 0;
    let mut i = 0;
    while i < BUCKETS.len() {
        let level = BUCKETS[i];
        if !level.tag.is_empty() {
            index.slot[i] = n as u8;
            index.entries[n] = level;
            n += 1;
        }
        i += 1;
    }
    index
};

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
pub(crate) struct Route {
    pub basic: bool,
    pub detail: bool,
}

impl Route {
    pub(crate) fn lookup(tag: &[u8], priority: u8) -> Self {
        if tag == b"DanpungLogEpoch" {
            return Self {
                basic: priority >= 4,
                detail: priority >= 4,
            };
        }
        if tag.is_empty() || tag.len() > 64 {
            return Self::default();
        }
        let mut slot = bucket(tag);
        loop {
            let Some(entry) = TAGS.entries.get(usize::from(TAGS.slot[usize::from(slot)])) else {
                return Self::default();
            };
            if tag == entry.tag {
                return Self {
                    basic: priority >= entry.basic,
                    detail: priority >= entry.detail,
                };
            }
            slot = slot.wrapping_add(1);
        }
    }

    /// No formatting or diagnostic allocation on the flight recorder's path.
    /// Keep a whole multiline frame if even one line may be selected. The
    /// writer applies the exact per-line gate before passing it to the filters.
    pub(crate) fn candidate(entry: Entry<'_>) -> bool {
        let route = Self::lookup(entry.tag, entry.priority);
        route.basic
            || route.detail
            || entry
                .message
                .split(|&b| b == b'\n')
                .any(|msg| high_signal(entry.tag, msg))
    }

    pub(crate) fn line(self, tag: &[u8], msg: &[u8]) -> Self {
        if self.basic && self.detail {
            return self;
        }
        let signal = high_signal(tag, msg);
        Self {
            basic: self.basic || signal && super::shared::has_numeric_diagnostic(tag, msg),
            detail: self.detail || signal,
        }
    }

    pub(crate) fn lines<'a>(entry: Entry<'a>, mut accept: impl FnMut(Self, &'a [u8], &'a [u8])) {
        let route = Self::lookup(entry.tag, entry.priority);
        for message in entry.message.split_inclusive(|&b| b == b'\n') {
            let msg = message.strip_suffix(b"\n").unwrap_or(message);
            let row = route.line(entry.tag, msg);
            if row.basic || row.detail {
                accept(row, message, msg);
            }
        }
    }
}

// This runs for *every* unrecognized kernel tag. A single pass replaces
// 15 searches of the entire body. An embedded producer can be anywhere.
pub(super) fn embedded(tag: &[u8], msg: &[u8]) -> bool {
    let mut rest = msg;
    let mut version = false;
    while let Some((&first, tail)) = rest.split_first() {
        let matched = match first {
            b'v' => {
                version |= tail.starts_with(b"=");
                false
            }
            b'A' => rest.starts_with(b"AC : Recv ->") || rest.starts_with(b"AC : Send <-"),
            b'd' => rest.starts_with(b"danpung-"),
            b'a' if tail.starts_with(b"a") => {
                rest.starts_with(b"aaside ")
                    || rest.starts_with(b"aacompact ")
                    || rest.starts_with(b"aatouch ")
                    || rest.starts_with(b"aadisp ")
                    || rest.starts_with(b"aavcfg ")
                    || rest.starts_with(b"aactl ")
                    || rest.starts_with(b"aasnap ")
            }
            b'c' => {
                rest.starts_with(b"ccbind ")
                    || rest.starts_with(b"climprobe ")
                    || rest.starts_with(b"cpdisp ")
            }
            b's' => rest.starts_with(b"stockrestore "),
            _ => false,
        };
        if matched {
            return true;
        }
        rest = tail;
    }
    version && super::records::lossless_probe_candidate(tag, msg)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sys::logger::RingId;
    #[test]
    fn compact_table_retains_empty_buckets_and_every_collision() {
        let mut visited = 0;
        for (expected, slot) in BUCKETS.iter().zip(TAGS.slot) {
            let actual = TAGS.entries.get(usize::from(slot));
            if expected.tag.is_empty() {
                assert!(actual.is_none());
            } else {
                assert_eq!(
                    actual.map(|v| (v.tag, v.basic, v.detail)),
                    Some((expected.tag, expected.basic, expected.detail))
                );
                visited += 1;
            }
        }
        assert_eq!(visited, LABELS);
        assert!(std::mem::size_of_val(&TAGS) < std::mem::size_of_val(&BUCKETS));
    }

    #[test]
    fn embedded_records_match_the_independent_substring_rules() {
        let keys: &[&[u8]] = &[
            b"AC : Recv ->",
            b"AC : Send <-",
            b"danpung-",
            b"aaside ",
            b"aacompact ",
            b"aatouch ",
            b"aadisp ",
            b"aavcfg ",
            b"aactl ",
            b"aasnap ",
            b"ccbind ",
            b"climprobe ",
            b"cpdisp ",
            b"stockrestore ",
        ];
        for probe in keys.iter().chain(&[
            b"cpuisync v=2 seq=7".as_slice(),
            b"v=",
            b"cpdim v=1",
            b"vX",
            b"",
        ]) {
            for n in 0..=probe.len() {
                for lead in [
                    b"".as_slice(),
                    b"v=x",
                    b"[AirPlay] ",
                    b"X src=aa ",
                    b"vvv",
                    b"aaaa",
                    b"\xFF",
                ] {
                    let msg = [lead, &probe[..n]].concat();
                    let expected = keys.iter().any(|k| super::super::shared::has(&msg, k))
                        || (super::super::shared::has(&msg, b"v=")
                            && super::super::records::lossless_probe_candidate(b"Other", &msg));
                    assert_eq!(embedded(b"Other", &msg), expected, "{msg:?}");
                }
            }
        }
    }

    #[test]
    fn indexed_gate_matches_both_original_filters_at_all_thresholds() {
        for (name, _) in BASIC_TAG_SPEC.iter().chain(DETAIL_TAG_SPEC).chain(&[
            ("", 0),
            ("DanpungLogEpoch", 0),
            ("Other", 0),
            ("danpung-", 0),
            ("Danpunglane", 0),
        ]) {
            let tag = name.as_bytes();
            for priority in 2..=8 {
                for msg in [
                    b"ordinary".as_slice(),
                    b"VFY: rejecting Lkr/danpung/cpc/A;",
                    b"aadisp v=1 seq=3",
                    b"AC : Recv -> warn",
                    b"media v=3 x",
                    b"x\naadisp v=1 seq=3\n",
                    b"bad\xff\xfe\n",
                ] {
                    let e = Entry {
                        ring: RingId::Main,
                        sec: 0,
                        nsec: 0,
                        pid: 1,
                        tid: 1,
                        priority,
                        tag,
                        message: msg,
                    };
                    let mut expected = Vec::new();
                    for text in msg.split_inclusive(|&b| b == b'\n') {
                        let body = text.strip_suffix(b"\n").unwrap_or(text);
                        let signal = high_signal(tag, body);
                        let basic = e.allowed(BASIC_TAG_SPEC)
                            || signal && numeric_diagnostic(tag, body).is_some();
                        let detail = e.allowed(DETAIL_TAG_SPEC) || signal;
                        if basic || detail {
                            expected.push((Route { basic, detail }, text, body));
                        }
                    }
                    let mut got = Vec::new();
                    Route::lines(e, |a, b, c| got.push((a, b, c)));
                    assert_eq!(expected, got);
                    assert_eq!(Route::candidate(e), !got.is_empty());
                }
            }
        }
    }
}
