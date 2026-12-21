// SPDX-License-Identifier: GPL-3.0-or-later
//! Eight ordered numeric snapshots. No address, user text or raw packet data.
//! Memory rows use run=0 until the writer allocates its process ordinal under the directory lock.
use super::{append, decimal, LinkDiagnostics, FIELD_COUNT};

const MAX_ROWS: usize = 8;
const WIDTH: usize = 8 + FIELD_COUNT + 3;
pub(crate) const MAX_BYTES: usize = 4096;
const _: () = assert!(MAX_ROWS * WIDTH * 12 <= MAX_BYTES);
type Row = [i32; WIDTH];

#[derive(Clone, Copy)]
pub(crate) struct Metadata {
    start: u64,
    end: i32,
    pick: [i32; 3],
    requests: i32,
    idle_transitions: i32,
    setup_replied: bool,
    lp_seen: bool,
    lp_offered: bool,
}

impl Metadata {
    pub(super) const EMPTY: Self = Self {
        start: 0, end: -1, pick: [0; 3], requests: 0, idle_transitions: 0,
        setup_replied: false, lp_seen: false, lp_offered: false,
    };

    pub(super) fn request(&mut self) {
        self.requests = self.requests.saturating_add(1);
    }

    pub(super) fn entered_idle(&mut self) {
        self.idle_transitions = self.idle_transitions.saturating_add(1);
    }
}

/// Elapsed-realtime values share a positive 31-bit representation on disk.
fn tick(ms: u64) -> i32 { (ms & i32::MAX as u64) as i32 }

/// Only the original selection fields from DanpungPendingSwitch.noteSwitchActivity.
/// Later retries and teardown activity advance the other sequence, independently.
pub(crate) fn selection(raw: &[u8]) -> Option<(i32, u64, i32)> {
    let mut fields = raw.split(|b| *b == b';');
    if fields.next()? != b"v2" { return None; }
    let mut number = || {
        let s = fields.next()?;
        if s.is_empty() || !s.iter().all(u8::is_ascii_digit) { return None; }
        core::str::from_utf8(s).ok()?.parse::<u64>().ok()
    };
    let seq = number()?;
    let _activity = number()?;
    let selected = number()?;
    let at = number()?;
    let kind = number()?;
    if fields.next().is_some() || seq > 99_999_999 || !(1..=99_999_999).contains(&selected)
        || at == 0 || !matches!(kind, 1 | 2) { return None; }
    Some((selected as i32, at, kind as i32))
}

impl LinkDiagnostics {
    pub(crate) fn begin_history(&mut self, boot_ms: u64) {
        self.history.start = boot_ms;
    }

    pub(crate) fn selection_at_start(&mut self, pick: (i32, u64, i32)) {
        let (seq, at, kind) = pick;
        if self.history.start.checked_sub(at).is_some_and(|elapsed| elapsed < 120_000) {
            self.history.pick = [seq, tick(at), kind];
        }
    }

    pub(crate) fn finish_history(&mut self, boot_ms: u64) {
        if self.history.end < 0 {
            self.history.end = tick(boot_ms);
        }
    }

    pub(crate) fn ongoing(&self) -> bool {
        self.real_end == 0 && self.history.end < 0
    }

    pub(crate) fn setup_replied(&mut self) { self.history.setup_replied = true; }

    /// Initial negotiation only. Never rewrite a previous session's profile or a failed KA setup.
    pub(crate) fn low_power_selected(&mut self, offered: bool, prefer_tcp: bool) -> bool {
        if !self.ongoing() || self.history.lp_seen {
            return false;
        }
        self.history.lp_seen = true;
        self.history.lp_offered = offered;
        let use_tcp = offered && prefer_tcp && !self.history.setup_replied
            && self.profile == 1 && self.keepalive_error == 0;
        self.low_power(offered && !use_tcp);
        use_tcp
    }

    pub(crate) fn lp_observed(&self) -> bool { self.history.lp_seen }
}

#[derive(Clone, Copy)]
pub(crate) struct Recent {
    rows: [Row; MAX_ROWS],
}

impl Recent {
    pub(crate) const fn empty() -> Self {
        Self { rows: [[0; WIDTH]; MAX_ROWS] }
    }

    // Insertion is bounded even if disk locking fails for multiple rapid reconnects.
    fn insert(&mut self, mut row: Row) {
        for entry in self.rows.iter_mut().rev() {
            core::mem::swap(entry, &mut row);
            if row[0] == 0 { break; }
        }
    }

    pub(crate) fn push(&mut self, state: &LinkDiagnostics, closed: bool, at: u32) {
        let m = state.history;
        let observed = i32::from(state.frame_ms.is_some())
            | (i32::from(state.audio_ms.is_some()) << 1)
            | (i32::from(m.lp_offered) << 2)
            | (i32::from(m.lp_seen) << 3);
        let meta = [1, 0, tick(m.start), m.end, i32::from(closed), m.requests, m.idle_transitions, observed];
        let mut row = [0; WIDTH];
        for (dst, value) in row.iter_mut().zip(meta.into_iter().chain(state.values(at)).chain(m.pick)) {
            *dst = value;
        }
        self.insert(row);
    }

    fn present(&self) -> impl Iterator<Item = &Row> {
        self.rows.iter().filter(|r| r[0] == 1)
    }

    pub(crate) fn decode(data: &[u8]) -> Option<Self> {
        let mut result = Self::empty();
        if data.is_empty() { return Some(result); }
        if data.len() > MAX_BYTES { return None; }
        for (i, line) in data.strip_suffix(b"\n")?.split(|b| *b == b'\n').enumerate() {
            if i >= MAX_ROWS { return None; }
            let mut row = [0; WIDTH];
            let mut fields = line.split(|b| *b == b' ');
            for (j, col) in row.iter_mut().enumerate() {
                let word = fields.next()?;
                if word.len() > 11 || word.starts_with(b"+") || word.starts_with(b"-0")
                    || word.len() > 1 && word.starts_with(b"0") { return None; }
                let n = core::str::from_utf8(word).ok()?.parse::<i32>().ok()?;
                let valid = match j {
                    0 => n == 1,
                    1 | 9 => n > 0,
                    3 | 23..=26 | 34..=35 => n >= -1,
                    4 | 12 => matches!(n, 0 | 1),
                    7 => (0..=15).contains(&n),
                    8 => n == 2,
                    10 | 27 => (0..=3).contains(&n),
                    11 | 14 | 18 | 28 | 33 => true,
                    13 => (0..=4).contains(&n),
                    15 | 30 => (0..=5).contains(&n),
                    36 => (0..=99_999_999).contains(&n),
                    38 => (0..=2).contains(&n),
                    _ => n >= 0,
                };
                if !valid { return None; }
                *col = n;
            }
            if fields.next().is_some() || (row[36] == 0) != (row[38] == 0)
                || (row[36] == 0 && row[37] != 0) { return None; }
            result.insert(row);
        }
        Some(result)
    }

    pub(crate) fn next_run(data: &[u8]) -> Option<i32> {
        Some(Self::decode(data)?.last_run().checked_add(1).unwrap_or(1))
    }

    fn last_run(&self) -> i32 {
        self.rows.last().map_or(0, |row| row[1])
    }

    /// Replace this process's whole in-memory window; keep older process runs at the front.
    /// The caller holds the directory lock. It never serializes session pointers or clock strings.
    pub(crate) fn encode(&self, run: i32, prior: &[u8], out: &mut [u8]) -> Option<usize> {
        let previous = Self::decode(prior)?;
        let last = previous.last_run();
        if run <= 0 || (last != 0 && last != run && last.checked_add(1).unwrap_or(1) != run) {
            return None;
        }
        let older = || previous.present().filter(|r| r[1] != run);
        let drop_count = older().count().saturating_add(self.present().count()).saturating_sub(MAX_ROWS);
        let capacity = out.len();
        let mut rest = out;
        for row in older().skip(drop_count).chain(self.present()) {
            for (i, &value) in row.iter().enumerate() {
                if i != 0 { rest = append(rest, b" ")?; }
                let value = if i == 1 && value == 0 { run } else { value };
                let mut buf = [0; 11];
                rest = append(rest, decimal(value, &mut buf))?;
            }
            rest = append(rest, b"\n")?;
        }
        Some(capacity.saturating_sub(rest.len()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::link_v2::{EndCause, LinkInput, RequestFamily};

    fn at(n: i32) -> Result<LinkDiagnostics, &'static str> {
        LinkDiagnostics::new(n).ok_or("invalid generation for link history fixture")
    }

    #[test]
    fn initial_transport_requires_the_first_offer_and_a_successful_tcp_profile() -> Result<(), &'static str> {
        let mut d = at(1)?;
        d.keepalive(1, 0, 42);
        assert!(d.low_power_selected(true, true));
        assert!(d.lp_observed() && !d.low_power);
        assert!(!d.low_power_selected(true, true));
        for (profile, error) in [(0,0),(1,-1),(2,0),(3,0)] {
            let mut d = at(2)?;
            d.keepalive(profile, error, 42);
            assert!(!d.low_power_selected(true, true));
            assert!(d.low_power);
        }
        let mut ended = at(3)?;
        ended.keepalive(1, 0, 20);
        ended.end(EndCause::SessionDied, -1, 30);
        assert!(!ended.low_power_selected(true, true));
        Ok(())
    }

    #[test]
    fn later_setup_and_developer_changes_cannot_reselect_transport() -> Result<(), &'static str> {
        let mut replied = at(1)?;
        replied.keepalive(1, 0, 1);
        replied.setup_replied();
        assert!(!replied.lp_observed());
        assert!(!replied.low_power_selected(true, true));
        assert!(replied.low_power);

        let mut disabled = at(2)?;
        disabled.keepalive(1, 0, 1);
        assert!(!disabled.low_power_selected(true, false));
        assert!(!disabled.low_power_selected(true, true));
        assert!(disabled.low_power);

        let mut missing = at(3)?;
        missing.keepalive(1, 0, 1);
        assert!(!missing.low_power_selected(false, true));
        assert!(!missing.low_power_selected(true, true));
        assert!(!missing.low_power);
        Ok(())
    }

    #[test]
    fn stale_or_post_session_switch_cannot_be_attributed_to_an_earlier_start() -> Result<(), &'static str> {
        let mut d = at(1)?;
        d.begin_history(2147483658);
        for invalid in [b"v2;3;88;3;;1".as_slice(),b"v2;3;88;3;88;3",b"v2;3;88;3;88;1;extra",b"v2;3;88;3;88x;1"] {
            assert!(selection(invalid).is_none());
        }
        for stamp in [2147363658,2147483659,10] {
            d.selection_at_start((3,stamp,1));
            assert_eq!(d.history.pick,[0;3]);
        }
        d.selection_at_start(selection(b"v2;6;2147483660;3;2147483649;1").ok_or("valid selection rejected")?);
        d.selection_at_start((8,2147483660,2));
        let mut recent = Recent::empty();
        recent.push(&d,false,40);
        assert_eq!(recent.rows[7][36..],[3,1,1]);
        let saved = bytes(&recent,1,&[])?;
        assert_eq!(Recent::decode(&saved).ok_or("history decode rejected")?.rows[7][36..],[3,1,1]);
        Ok(())
    }

    fn bytes(recent: &Recent, run: i32, prior: &[u8]) -> Result<std::vec::Vec<u8>, &'static str> {
        let mut data = [0u8; MAX_BYTES];
        let n = recent.encode(run, prior, &mut data).ok_or("history encode rejected")?;
        Ok(data.get(..n).ok_or("encoded history exceeds maximum")?.to_vec())
    }

    #[test]
    fn r2_ka3_disconnect_remains_after_multiple_later_sessions() -> Result<(), &'static str> {
        let mut d = at(4)?;
        d.begin_history(356_000);
        d.keepalive(3, 0, 100);
        d.keepalive(3, 0, 200);
        d.keepalive(2, -7, 400);
        LinkInput::Request(RequestFamily::Rtsp).apply(&mut d, 29_462);
        d.low_power_selected(true, true);
        d.end(EndCause::SessionDied, -1, 30_244);
        d.finish_history(386_244);
        d.end(EndCause::Disconnect, -71, 30_990);
        d.finish_history(391_001);
        let mut recent = Recent::empty();
        recent.push(&d, true, 42_000);
        for i in 5..=11 { recent.push(&at(i)?, false, 45_000); }
        let encoded = bytes(&recent, 1, &[])?;
        let parsed = Recent::decode(&encoded).ok_or("history decode rejected")?;
        let first = parsed.rows[0];
        assert_eq!(first[0..8], [1, 1, 356000, 386244, 1, 1, 1, 12]);
        assert_eq!(first[8..13], [2,4,3,-7,1]);
        assert_eq!(first[27..30], [2,-1,0]);
        assert_eq!(first[34..36], [782,30144]);
        assert_eq!(parsed.rows[7][9], 11);
        recent.push(&at(12)?, false, 46_000);
        let shifted = Recent::decode(&bytes(&recent, 1, &encoded)?).ok_or("history decode rejected")?;
        assert_eq!(shifted.rows[0][9], 5);
        assert_eq!(shifted.rows[7][9], 12);
        Ok(())
    }

    #[test]
    fn separate_runs_reuse_generation_numbers_without_overwriting_previous_records() -> Result<(), &'static str> {
        let mut old = Recent::empty();
        let mut d = at(1)?;
        d.begin_history(5);
        d.main_audio(10);
        d.frame(20);
        d.teardown_begin(30);
        assert!(d.teardown_finished(false));
        old.push(&d, false, 41);
        let prior = bytes(&old, 99, &[])?;
        let mut new = Recent::empty();
        new.push(&at(1)?, false, 0);
        let run = Recent::next_run(&prior).ok_or("missing run")?;
        assert_eq!(run, 100);
        let now = bytes(&new, run, &prior)?;
        assert_eq!(bytes(&new, run, &now)?, now);
        assert!(now.starts_with(&prior));
        let parsed = Recent::decode(&now).ok_or("history decode rejected")?;
        assert_eq!(parsed.rows[6][0..8], [1,99,5,-1,0,0,0,3]);
        assert_eq!(parsed.rows[6][27..30], [0,-1,1]);
        assert_eq!(parsed.rows[7][1], 100);
        assert_eq!(parsed.rows[7][9], 1);
        assert_eq!(Recent::next_run(&bytes(&new, i32::MAX, &[])?), Some(1));
        Ok(())
    }

    #[test]
    fn bounded_format_rejects_truncated_malformed_and_out_of_range_records() -> Result<(), &'static str> {
        let mut recent = Recent::empty();
        recent.push(&at(1)?, true, 0);
        let data = bytes(&recent, 1, &[])?;
        let text = core::str::from_utf8(&data).map_err(|_| "non-UTF8 history")?;
        assert_eq!(text.split_whitespace().count(), 39);
        assert_eq!(Recent::next_run(&[]), Some(1));
        let truncated = data.strip_suffix(b"\n").ok_or("missing history delimiter")?;
        assert!(Recent::next_run(truncated).is_none());
        assert!(Recent::next_run(&data.repeat(9)).is_none());
        assert!(Recent::next_run(&[b'0'; MAX_BYTES+1]).is_none());
        for bad in ["-1","0","010","2147483648","*","1 2","3\r","ssid"] {
            let changed = text.replacen("1 1 ", &std::format!("1 {bad} "), 1);
            assert!(Recent::next_run(changed.as_bytes()).is_none());
        }
        for bad in ["4", "16", "-1"] {
            let column = if bad == "4" {10} else {7};
            let mut nums: std::vec::Vec<_> = text.split_whitespace().collect();
            *nums.get_mut(column).ok_or("missing history column")? = bad;
            assert!(Recent::next_run(std::format!("{}\n",nums.join(" ")).as_bytes()).is_none());
        }
        assert!(recent.encode(1, &[], &mut [0;8]).is_none());
        Ok(())
    }
}
