// SPDX-License-Identifier: GPL-3.0-or-later
//! Live diagnostic snapshot and admission to the early-event log.
//! Consume only already-filtered lines and keep repeated fields in their
//! existing buffers. The memory-only incident recorder never writes here.
use super::{
    after, chop, digits, gm, has, is_file, nb, num, pm, put, sw, tokens, uptime_secs, write_atomic,
    BasicFilter, Ln, B,
};

/// First exact shell word wins. The remainder may contain another '='.
fn field<'a>(row: &'a [u8], name: &[u8]) -> Option<&'a [u8]> {
    tokens(row).find_map(|word| word.strip_prefix(name)?.strip_prefix(b"="))
}

/// One reused output buffer. The order and separators are the live.kv contract.
struct Snapshot(B);

impl Snapshot {
    fn key(&mut self, key: &[u8]) {
        if !self.0.is_empty() {
            self.0.push(b'\n');
        }
        self.0.extend_from_slice(key);
    }
    fn pair(&mut self, key: &[u8], value: &[u8]) {
        self.key(key);
        self.0.push(b'=');
        self.0.extend_from_slice(value);
    }
    fn number(&mut self, key: &[u8], number: i32) {
        self.key(key);
        self.0.push(b'=');
        put(&mut self.0, number);
    }
    fn slot(&mut self, key: &[u8], index: usize, value: &[u8]) {
        self.key(key);
        put(&mut self.0, index as i32);
        self.0.push(b'=');
        self.0.extend_from_slice(value);
    }
}

impl BasicFilter {
    pub(super) fn audio_note(&mut self) {
        let o = self.out.as_slice();
        let why = if sw(o, b"systemevent v=1 domain=8 event=1 a=1 ") {
            2
        } else if sw(o, b"systemevent v=1 domain=1 event=1 a=1 b=-1 ")
            || sw(o, b"systemevent v=1 domain=1 event=1 a=1 b=-2 ")
        {
            3
        } else if sw(o, b"systemevent v=1 domain=8 event=2 a=0 ") {
            4
        } else {
            return;
        };
        let Some(up) = uptime_secs() else { return };
        if up - self.audio_want_at < 2 {
            return;
        }
        self.audio_want_at = up;
        let mut t = nb(up);
        t.push(b' ');
        put(&mut t, why);
        write_atomic(&self.p("audiowant.tmp"), &self.p("audiowant"), &t);
    }

    fn near_note(&mut self) {
        let Some(up) = uptime_secs() else { return };
        if up - self.near_at < 2 {
            return;
        }
        self.near_at = up;
        write_atomic(&self.p("near.tmp"), &self.p("near"), &nb(up));
    }

    pub(super) fn live_note(&mut self, l: &Ln) {
        if self.cp_probe.observe(&self.out) {
            self.live_dirty = true;
        }
        let o = self.out.as_slice();
        for (p, k, which) in [
            (&b"systemevent v=1 domain=12 event=7 "[..], &b"b"[..], 0u8),
            (b"systemevent v=1 domain=12 event=8 ", b"a", 1),
            (b"systemevent v=1 domain=7 event=1 ", b"a", 2),
            (b"systemevent v=1 domain=7 event=2 ", b"a", 3),
        ] {
            if sw(o, p) {
                let target = match which {
                    0 => &mut self.live_gpm,
                    1 => &mut self.live_gpmmode,
                    2 => &mut self.live_dipo,
                    _ => &mut self.live_dipowl,
                };
                field(o, k).unwrap_or_default().clone_into(target);
                self.live_dirty = true;
                break;
            }
        }
        if let Some(b) = o.strip_prefix(b"src=aa navdiag ") {
            self.live_nav += 1;
            let lanes = field(b, b"lanes").unwrap_or_default();
            if lanes.iter().any(|c| (b'1'..=b'9').contains(c)) {
                self.live_nonzero += 1;
                l.stamp.clone_into(&mut self.live_last_nonzero);
            }
            let row = &mut self.live_navdiag;
            row.clear();
            for part in [
                b"steps=".as_slice(),
                field(b, b"steps").unwrap_or_default(),
                b" lanes=",
                lanes,
                b" frame=",
                field(b, b"frame").unwrap_or_default(),
                b" gate=",
                field(b, b"gate").unwrap_or_default(),
            ] {
                row.extend_from_slice(part);
            }
            self.live_dirty = true;
        } else if let Some(b) = o.strip_prefix(b"src=aa navmain ") {
            b.clone_into(&mut self.live_main);
            self.live_dirty = true;
            let meters = field(b, b"meters").unwrap_or_default();
            let decision = matches!(
                field(b, b"decision").unwrap_or_default(),
                b"3" | b"8" | b"10" | b"11"
            );
            if !(meters.is_empty() || sw(meters, b"-")) && num(meters) <= 500 {
                self.near_note();
            }
            if decision {
                self.near_note();
            }
        } else if sw(o, b"src=") && pm(o, b"src=", b" tbtout ") {
            chop(o, b"src=").clone_into(&mut self.live_tbt);
            self.fresh_tbt = true;
            self.live_dirty = true;
            let b = after(o, b" tbtout ");
            let d10 = field(b, b"d10").unwrap_or_default();
            let unit = field(b, b"unit").unwrap_or_default();
            if !sw(d10, b"-")
                && ((unit == b"0" && num(d10) <= 5000) || (unit == b"1" && num(d10) <= 5))
            {
                self.near_note();
            }
        } else if sw(o, b"cpdiag ") {
            let st = field(o, b"stage").unwrap_or_default();
            if let [c @ b'1'..=b'6'] = st {
                if let Some(line) = self.live_cp.get_mut(usize::from(c - b'0')) {
                    line.clear();
                    line.extend_from_slice(chop(o, b"cpdiag "));
                    self.live_dirty = true;
                }
            }
        } else if let Some(b) = o.strip_prefix(b"src=aa navsession ") {
            b.clone_into(&mut self.live_session);
            field(b, b"lanestate")
                .unwrap_or_default()
                .clone_into(&mut self.live_n);
            field(b, b"state")
                .unwrap_or_default()
                .clone_into(&mut self.live_m);
            self.live_dirty = true;
            self.live_now = true;
        } else if let Some(b) = o.strip_prefix(b"src=aa navproto ") {
            b.clone_into(&mut self.live_proto);
            self.live_dirty = true;
        } else if let Some(b) = o.strip_prefix(b"src=aa navinit ") {
            b.clone_into(&mut self.live_init);
            self.live_dirty = true;
        } else if sw(o, b"systemevent v=1 domain=8 ")
            || sw(o, b"systemevent v=1 domain=9 ")
            || gm(o, b"systemevent v=1 domain=1[01678] *")
            || sw(o, b"systemevent v=1 domain=1 event=9 ")
            || gm(o, b"systemevent v=1 domain=1 event=[12][0-9] *")
            || sw(o, b"systemevent v=1 domain=6 event=18 ")
        {
        } else if [
            &b"switchdiag "[..],
            b"ppowner ",
            b"systemevent ",
            b"connmask ",
            b"connstatus ",
            b"connselect ",
            b"conncancel ",
            b"aaver ",
            b"patdiag ",
        ]
        .iter()
        .any(|p| sw(o, p))
        {
            let index = self.live_index & 15;
            let line = &mut self.live_conn[index];
            line.clear();
            line.extend_from_slice(l.stamp);
            line.push(b' ');
            line.extend_from_slice(o);
            self.live_index = (index + 1) & 15;
            self.live_dirty = true;
            self.live_now = true;
            if sw(o, b"patdiag v=1 ev=2 ") {
                self.near_note();
            }
        } else if (has(o, b" dist ") || sw(o, b"dist ")) && l.tag == b"DanpungLane" {
            if let Some(m) = field(o, b"m") {
                if digits(m) && num(m) <= 500 {
                    self.near_note();
                }
            }
        }
    }

    pub(super) fn live_write(&mut self, force: bool, live: bool) {
        if !live {
            if !is_file(&self.p("live.kv")) && !self.live_dirty {
                return;
            }
        } else if !self.live_dirty {
            return;
        }
        let Some(up) = uptime_secs() else { return };
        if !(force || self.live_now || up > self.live_at) {
            return;
        }
        self.live_at = up;
        self.live_dirty = false;
        self.live_now = false;
        let mut t = Snapshot(std::mem::take(&mut self.line_buf));
        t.0.clear();
        t.pair(b"live", if live { b"1" } else { b"0" });
        t.number(b"up", up);
        t.number(b"input", self.input);
        t.number(b"accepted", self.accepted);
        t.pair(b"lane.summary", &self.live_n);
        t.0.push(b'/');
        t.0.extend_from_slice(&self.live_m);
        if let Some(row) = self.cp_probe.snapshot() {
            t.pair(b"lane.cp_probe", row.as_bytes());
        }
        t.number(b"lane.navdiag_lines", self.live_nav);
        t.number(b"lane.navdiag_nonzero", self.live_nonzero);
        t.pair(b"lane.last_nonzero", &self.live_last_nonzero);
        t.pair(b"lane.navdiag", &self.live_navdiag);
        t.pair(b"lane.navmain", &self.live_main);
        t.pair(b"lane.tbtout", &self.live_tbt);
        t.pair(b"lane.navsession", &self.live_session);
        t.pair(b"lane.navproto", &self.live_proto);
        t.pair(b"lane.navinit", &self.live_init);
        for i in 1..7 {
            t.slot(b"lane.cp", i, &self.live_cp[i]);
        }
        t.pair(b"state.gpm", &self.live_gpm);
        t.pair(b"state.gpmmode", &self.live_gpmmode);
        t.pair(b"state.dipo", &self.live_dipo);
        t.pair(b"state.dipowireless", &self.live_dipowl);
        if !self.nav.summary.is_empty() {
            t.pair(b"navaudio", &self.nav.summary);
        }
        if !self.cpl_native.is_empty() {
            t.pair(b"cplink.native", &self.cpl_native);
        }
        if self.cpl_gen > 0 {
            t.number(b"cplink.gen", self.cpl_gen);
            t.number(b"cplink.active", self.cpl_active);
            t.pair(b"cplink.last_fault", &self.cpl_fault);
            t.number(b"cplink.last_event", self.cpl_last);
            for (i, ((&count, first), end)) in self
                .cpl_count
                .iter()
                .zip(&self.cpl_first)
                .zip(&self.cpl_end)
                .enumerate()
                .skip(1)
            {
                if count > 0 {
                    t.slot(b"cplink.", i, first);
                    t.0.push(b',');
                    t.0.extend_from_slice(end);
                    t.0.push(b',');
                    put(&mut t.0, count);
                }
            }
        }
        for i in 0..16usize {
            t.slot(b"conn.", i, &self.live_conn[(self.live_index + i) & 15]);
        }
        write_atomic(&self.p("live.kv.tmp"), &self.p("live.kv"), &t.0);
        self.line_buf = t.0;
    }

    pub(super) fn head_sig_take(&mut self) -> bool {
        let o = self.out.as_slice();
        if !gm(o, b"systemevent v=1 domain=* event=*") {
            return true;
        }
        let (Some(domain), Some(event)) = (field(o, b"domain"), field(o, b"event")) else {
            return true;
        };
        let value = field(o, b"a").unwrap_or(b"-");
        let pat = &mut self.head_pattern;
        pat.clear();
        for part in [b" ".as_slice(), domain, b".", event, b".", value, b" "] {
            pat.extend_from_slice(part);
        }
        let [first, second, third] = &mut self.head_seen;
        let target = if has(third, pat) {
            self.head_sig_dropped += 1;
            return false;
        } else if has(second, pat) {
            third
        } else if has(first, pat) {
            second
        } else {
            first
        };
        target.extend_from_slice(pat.strip_prefix(b" ").unwrap_or(pat));
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::logd::shared::cat;

    #[test]
    fn first_named_word_matches_the_legacy_lookup() {
        for row in [
            b"".as_slice(),
            b"a",
            b"a=",
            b"a==a a=4",
            b"\t a1=9  aa=18\na=2\ta=56 ",
            b"steps=7 lanes=00212 frame=23 gate=-1",
            b"systemevent v=1 domain=7 event=2 a=0 b=-1",
            b"a=\x00\x01 x=3\xff a=9",
        ] {
            for key in [
                b"a".as_slice(),
                b"domain",
                b"lanes",
                b"frame",
                b"steps",
                b"event",
                b"gate",
            ] {
                let lead = cat(&[key, b"="]);
                let prior = crate::logd::shared::words(row)
                    .into_iter()
                    .find(|s| s.starts_with(&lead))
                    .map(|s| after(s, b"="));
                assert_eq!(field(row, key), prior);
            }
        }
    }

    #[test]
    fn repeat_gate_is_per_domain_event_and_value() {
        let mut f = BasicFilter::retrospective();
        for row in [
            b"systemevent v=1 domain=7 event=1 a=2".as_slice(),
            b"systemevent v=1 domain=7 event=1 a=20",
            b"systemevent v=1 domain=7 event=1",
            b"systemevent v=1 domain=17 event=1",
            b"systemevent v=1 domain=7 event=11 a=2",
        ] {
            row.clone_into(&mut f.out);
            for expected in [true, true, true, false] {
                assert_eq!(f.head_sig_take(), expected);
            }
        }
        assert_eq!(f.head_sig_dropped, 5);
        b"systemevent v=1 domain=7 event=1 a=2 b=9"
            .as_slice()
            .clone_into(&mut f.out);
        assert!(!f.head_sig_take());
    }

    #[test]
    fn long_then_short_records_have_no_stale_fields() {
        let mut f = BasicFilter::retrospective();
        let ln = Ln {
            date: b"12-21",
            clock: b"21:23:45.678",
            stamp: b"12-21 21:23:45.678",
            pid: b"3",
            tid: b"8",
            level: b"I",
            tag: b"DanpungLane",
            msg: b"private input",
        };
        ln.render(&mut f.line_buf, b"long row to be replaced");
        ln.render(&mut f.line_buf, b"ok");
        assert_eq!(f.line_buf, b"12-21 21:23:45.678 3 8 I DanpungLane: ok");
        for body in [
            b"src=aa navdiag steps=17 lanes=001 frame=310 gate=101".as_slice(),
            b"src=aa navdiag frame=1 lanes=0",
            b"src=aa navsession lanestate=17 state=2",
            b"src=aa navsession state=0",
        ] {
            body.clone_into(&mut f.out);
            f.live_note(&ln);
        }
        assert_eq!(f.live_navdiag, b"steps= lanes=0 frame=1 gate=");
        assert_eq!((f.live_nav, f.live_nonzero), (2, 1));
        assert_eq!(f.live_last_nonzero, ln.stamp);
        assert_eq!(f.live_session, b"state=0");
        assert_eq!(f.live_m, b"0");
        assert!(f.live_n.is_empty());
        let mut out = Snapshot(Vec::new());
        out.number(b"live", 1);
        out.slot(b"conn.", 15, &f.live_session);
        out.number(b"signed", i32::MIN);
        assert_eq!(out.0, b"live=1\nconn.15=state=0\nsigned=-2147483648");
    }
}
